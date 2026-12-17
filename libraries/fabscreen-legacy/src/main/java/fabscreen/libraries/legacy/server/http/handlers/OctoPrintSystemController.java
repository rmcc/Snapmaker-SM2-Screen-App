package fabscreen.libraries.legacy.server.http.handlers;

import com.yanzhenjie.andserver.annotation.GetMapping;
import com.yanzhenjie.andserver.annotation.PathVariable;
import com.yanzhenjie.andserver.annotation.PostMapping;
import com.yanzhenjie.andserver.annotation.RestController;
import com.yanzhenjie.andserver.framework.body.JsonBody;
import com.yanzhenjie.andserver.http.HttpRequest;
import com.yanzhenjie.andserver.http.HttpResponse;
import com.yanzhenjie.andserver.util.StatusCode;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;

import fabscreen.libraries.legacy.data.Constants;
import fabscreen.libraries.legacy.data.ISlaveComputer;
import fabscreen.libraries.legacy.data.print.MachinePrintJobState;
import fabscreen.libraries.legacy.data.serial.fabpacket.FabPacketContent;
import fabscreen.libraries.legacy.lib.LogHelper;
import fabscreen.libraries.legacy.server.http.OctoPrintAuthManager;

@RestController
public class OctoPrintSystemController extends BaseRequestHandler {

    private JSONArray buildPermissions() {
        return new JSONArray()
                .put("ADMIN")
                .put("CONTROL")
                .put("FILES_UPLOAD")
                .put("PRINT")
                .put("STATUS")
                .put("SETTINGS_READ")
                .put("CONNECTION");
    }

    @PostMapping("/api/login")
    void postLogin(HttpRequest request, HttpResponse response) {
        try {
            if (!OctoPrintAuthManager.isRequestAuthorized(request)) {
                response.setStatus(StatusCode.SC_FORBIDDEN);
                response.setBody(new JsonBody(new JSONObject().put("error", "Invalid login or API key")));
                return;
            }
            String sessionToken = OctoPrintAuthManager.getInstance().createSessionForRequest(request);
            JSONObject user = new JSONObject();
            user.put("name", "snapmaker");
            user.put("active", true);
            user.put("admin", true);
            user.put("user", true);
            user.put("session", sessionToken);
            user.put("_is_external_client", true);
            user.put("permissions", buildPermissions());

            response.setHeader("Set-Cookie", "session=" + sessionToken + "; Path=/; HttpOnly");
            response.setStatus(StatusCode.SC_OK);
            response.setBody(new JsonBody(user));
        } catch (JSONException e) {
            LogHelper.log(e);
        }
    }

    @GetMapping("/api/currentuser")
    void getCurrentUser(HttpRequest request, HttpResponse response) {
        try {
            if (!OctoPrintAuthManager.isRequestAuthorized(request)) {
                response.setStatus(StatusCode.SC_FORBIDDEN);
                response.setBody(new JsonBody(new JSONObject().put("error", "No API key provided")));
                return;
            }
            JSONObject user = new JSONObject();
            user.put("name", "snapmaker");
            user.put("active", true);
            user.put("admin", true);
            user.put("user", true);
            user.put("_is_external_client", true);
            user.put("permissions", buildPermissions());
            response.setStatus(StatusCode.SC_OK);
            response.setBody(new JsonBody(user));
        } catch (JSONException e) {
            LogHelper.log(e);
        }
    }

    @GetMapping("/api/server")
    void getServerStatus(HttpRequest request, HttpResponse response) {
        try {
            JSONObject res = new JSONObject();
            res.put("version", "1.10.2");
            res.put("safemode", JSONObject.NULL);
            res.put("online", true);
            response.setStatus(StatusCode.SC_OK);
            response.setBody(new JsonBody(res));
        } catch (JSONException e) {
            LogHelper.log(e);
        }
    }

    @GetMapping("/plugin/appkeys/probe")
    void probeAppKeys(HttpResponse response) {
        response.setStatus(StatusCode.SC_NO_CONTENT);
    }

    @PostMapping("/plugin/appkeys/request")
    void requestAppKey(HttpRequest request, HttpResponse response) {
        try {
            JSONObject body = readJsonBody(request);
            String appName = body.optString("app", "OctoPrint Client");
            String appToken = OctoPrintAuthManager.getInstance().requestAppKey(appName, request);
            JSONObject res = new JSONObject().put("app_token", appToken);
            response.setStatus(201);
            response.setBody(new JsonBody(res));
        } catch (JSONException e) {
            LogHelper.log(e);
        }
    }

    @GetMapping("/plugin/appkeys/request/{app_token}")
    void pollAppKey(@PathVariable("app_token") String appToken, HttpResponse response) {
        try {
            int state = OctoPrintAuthManager.getInstance().getAppKeyDecisionState(appToken);
            if (state == OctoPrintAuthManager.APP_KEY_APPROVED) {
                String apiKey = OctoPrintAuthManager.getInstance().consumeApprovedAppKey(appToken);
                if (apiKey != null) {
                    response.setStatus(StatusCode.SC_OK);
                    response.setBody(new JsonBody(new JSONObject().put("api_key", apiKey)));
                } else {
                    response.setStatus(StatusCode.SC_NOT_FOUND);
                }
            } else if (state == OctoPrintAuthManager.APP_KEY_PENDING) {
                response.setStatus(202);
                response.setBody(new JsonBody(new JSONObject().put("message", "Awaiting decision")));
            } else {
                response.setStatus(StatusCode.SC_NOT_FOUND);
            }
        } catch (JSONException e) {
            LogHelper.log(e);
        }
    }

    @GetMapping("/api/printer/sd")
    void getSdState(HttpRequest request, HttpResponse response) {
        if (!OctoPrintAuthManager.ensureAuthorized(request, response)) return;
        try {
            response.setStatus(StatusCode.SC_OK);
            response.setBody(new JsonBody(new JSONObject().put("ready", true)));
        } catch (JSONException e) {
            LogHelper.log(e);
        }
    }

    @PostMapping("/api/printer/sd")
    void postSdCommand(HttpRequest request, HttpResponse response) {
        if (!OctoPrintAuthManager.ensureAuthorized(request, response)) return;
        response.setStatus(StatusCode.SC_NO_CONTENT);
    }

    @GetMapping("/api/printerprofiles")
    void getPrinterProfiles(HttpRequest request, HttpResponse response) {
        if (!OctoPrintAuthManager.ensureAuthorized(request, response)) return;
        try {
            int model = getModel().getMachineController().getMachineModel();
            int x = 320, y = 350, z = 330; // Default A350
            if (model == Constants.MACHINE_MODEL_SNAPMAKER_A150) { x = 160; y = 160; z = 145; }
            else if (model == Constants.MACHINE_MODEL_SNAPMAKER_A250) { x = 230; y = 250; z = 235; }

            boolean isDual = getModel().getMachineController().getHeadType() == Constants.HEAD_3DP_DUAL_EXTRUDER;

            JSONArray offsets = new JSONArray().put(new JSONArray().put(0).put(0));
            if (isDual) {
                offsets.put(new JSONArray().put(0).put(0));
            }

            JSONObject volume = new JSONObject()
                    .put("formFactor", "rectangular")
                    .put("origin", "lowerleft")
                    .put("width", x)
                    .put("depth", y)
                    .put("height", z);

            JSONObject extruder = new JSONObject()
                    .put("count", isDual ? 2 : 1)
                    .put("offsets", offsets)
                    .put("nozzleDiameter", 0.4)
                    .put("sharedNozzle", false);

            JSONObject profile = new JSONObject()
                    .put("id", "_default")
                    .put("name", getModel().getPreferences().getMachineName() != null
                            ? getModel().getPreferences().getMachineName() : "Snapmaker 2.0")
                    .put("model", "Snapmaker 2.0")
                    .put("default", true)
                    .put("current", true)
                    .put("heatedBed", true)
                    .put("heatedChamber", false)
                    .put("volume", volume)
                    .put("extruder", extruder);

            JSONObject profiles = new JSONObject().put("_default", profile);
            response.setStatus(StatusCode.SC_OK);
            response.setBody(new JsonBody(new JSONObject().put("profiles", profiles)));
        } catch (JSONException e) {
            LogHelper.log(e);
        }
    }

    @GetMapping("/api/settings")
    void getSettings(HttpRequest request, HttpResponse response) {
        if (!OctoPrintAuthManager.ensureAuthorized(request, response)) return;
        try {
            String name = getModel().getPreferences().getMachineName();
            JSONObject appearance = new JSONObject().put("name", name != null ? name : "Snapmaker 2.0");
            JSONObject webcam = new JSONObject().put("webcamEnabled", false);
            JSONObject feature = new JSONObject().put("sdSupport", false).put("temperatureGraph", true);
            JSONObject settings = new JSONObject()
                    .put("appearance", appearance)
                    .put("webcam", webcam)
                    .put("feature", feature)
                    .put("plugins", new JSONObject());
            response.setStatus(StatusCode.SC_OK);
            response.setBody(new JsonBody(settings));
        } catch (JSONException e) {
            LogHelper.log(e);
        }
    }

    @GetMapping("/api/system/commands")
    void getSystemCommands(HttpRequest request, HttpResponse response) {
        if (!OctoPrintAuthManager.ensureAuthorized(request, response)) return;
        try {
            JSONObject res = new JSONObject()
                    .put("core", new JSONArray())
                    .put("custom", new JSONArray());
            response.setStatus(StatusCode.SC_OK);
            response.setBody(new JsonBody(res));
        } catch (JSONException e) {
            LogHelper.log(e);
        }
    }

    @GetMapping("/api/system/info")
    void getSystemInfo(HttpRequest request, HttpResponse response) {
        if (!OctoPrintAuthManager.ensureAuthorized(request, response)) return;
        try {
            JSONObject info = new JSONObject()
                    .put("os.platform", "linux")
                    .put("os.release", "Android")
                    .put("os.machine", "armv7l")
                    .put("python.version", "3.11.0")
                    .put("octoprint.version", "1.10.2");

            response.setStatus(StatusCode.SC_OK);
            response.setBody(new JsonBody(new JSONObject().put("systeminfo", info)));
        } catch (JSONException e) {
            LogHelper.log(e);
        }
    }

    @GetMapping("/api/printer/command/custom")
    void getCustomCommands(HttpRequest request, HttpResponse response) {
        if (!OctoPrintAuthManager.ensureAuthorized(request, response)) return;
        try {
            response.setStatus(StatusCode.SC_OK);
            response.setBody(new JsonBody(new JSONObject().put("controls", new JSONArray())));
        } catch (JSONException e) {
            LogHelper.log(e);
        }
    }

    @GetMapping("/plugin/pluginmanager/plugins/versions")
    void getPluginVersions(HttpRequest request, HttpResponse response) {
        response.setStatus(StatusCode.SC_OK);
        response.setBody(new JsonBody(new JSONObject()));
    }

    @GetMapping("/api/snapmaker/addons")
    void getAddons(HttpRequest request, HttpResponse response) {
        if (!OctoPrintAuthManager.ensureAuthorized(request, response)) return;
        try {
            boolean encReady = getModel().getMachineController().isEnclosureReady();
            boolean purReady = getModel().getMachineController().isAirPurifierReady();
            int pending = (encReady ? 1 : 0) + (purReady ? 1 : 0);
            if (pending > 0) {
                java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(pending);
                if (encReady) {
                    getModel().getMachineController().updateEnclosureStatus()
                            .subscribe(status -> latch.countDown(), e -> latch.countDown());
                }
                if (purReady) {
                    getModel().getMachineController().updateAirPurifierFan()
                            .subscribe(fan -> latch.countDown(), e -> latch.countDown());
                }
                try {
                    latch.await(500, java.util.concurrent.TimeUnit.MILLISECONDS);
                } catch (InterruptedException ignored) {
                }
            }

            FabPacketContent.MachineStatus status = getModel().getMachineController().getMachineStatus();
            int headType = getModel().getMachineController().getHeadType();
            boolean isLaser = headType == Constants.HEAD_LASER
                    || headType == Constants.HEAD_LASER_10W
                    || headType == Constants.HEAD_LASER_20W
                    || headType == Constants.HEAD_LASER_40W
                    || headType == Constants.HEAD_LASER_2W_IR;

            boolean hasCrosshair = headType == Constants.HEAD_LASER_20W
                    || headType == Constants.HEAD_LASER_40W
                    || headType == Constants.HEAD_LASER_2W_IR;
            boolean isHighPowerLaser = headType == Constants.HEAD_LASER_20W
                    || headType == Constants.HEAD_LASER_40W;

            JSONObject res = new JSONObject();
            res.put("enclosureReady", encReady);
            res.put("enclosureLed", getModel().getMachineController().getEnclosureLed());
            res.put("enclosureFan", getModel().getMachineController().getEnclosureFan());
            res.put("enclosureDoorOpen", getModel().getMachineController().isEnclosureOpen());
            res.put("airPurifierReady", purReady);
            res.put("airPurifierOn", getModel().getMachineController().isAirPurifierFanOn());
            res.put("airPurifierSpeed", getModel().getMachineController().getAirPurifierFanSpeed());
            res.put("isLaser", isLaser);
            res.put("hasCrosshair", hasCrosshair);
            res.put("isHighPowerLaser", isHighPowerLaser);
            res.put("safeLaserPower", isLaser ? getModel().getMachineController().getLaserOutputPower() : 0.5f);
            res.put("lastThickness", getModel().getPreferences().getLaserMaterialThickness());
            res.put("measureX", getModel().getMachineController().getSizeX() * 0.5f - Constants.LASER_CAMERA_OFFSET_X + Constants.LASER_MEASURE_OFFSET_X);
            res.put("measureY", getModel().getMachineController().getSizeY() * 0.5f - Constants.LASER_CAMERA_OFFSET_Y);
            res.put("laserPower", status.laserPower);
            res.put("laserErrorState", getModel().getMachineController().getLaser10WErrorState());
            res.put("feedRate", status.feedRate);

            res.put("x", status.x);
            res.put("y", status.y);
            res.put("z", status.z);

            if (getModel().getMachineController().isRotaryModuleAvailable()) {
                res.put("b", status.b);
            }

            res.put("homed", getModel().getMachineController().isHomed());
            res.put("offsetX", getModel().getMachineController().getCoordinateOffsetX());
            res.put("offsetY", getModel().getMachineController().getCoordinateOffsetY());
            res.put("offsetZ", getModel().getMachineController().getCoordinateOffsetZ());
            response.setStatus(StatusCode.SC_OK);
            response.setBody(new JsonBody(res));
        } catch (JSONException e) {
            LogHelper.log(e);
        }
    }

    @PostMapping("/api/snapmaker/addons")
    void setAddons(HttpRequest request, HttpResponse response) {
        if (!OctoPrintAuthManager.ensureAuthorized(request, response)) return;
        JSONObject body = readJsonBody(request);
        if (body.has("enclosureLed") && getModel().getMachineController().isEnclosureReady()) {
            getModel().getSlaveComputer()
                    .setEnclosureLed(body.optInt("enclosureLed", 0))
                    .flatMap(success -> getModel().getMachineController().updateEnclosureStatus())
                    .subscribe(status -> {}, LogHelper::log);
        }
        if (body.has("enclosureFan") && getModel().getMachineController().isEnclosureReady()) {
            getModel().getSlaveComputer()
                    .setEnclosureFan(body.optInt("enclosureFan", 0))
                    .flatMap(success -> getModel().getMachineController().updateEnclosureStatus())
                    .subscribe(status -> {}, LogHelper::log);
        }
        if (body.has("airPurifierOn") && getModel().getMachineController().isAirPurifierReady()) {
            getModel().getMachineController()
                    .setAirPurifierEnabled(body.optBoolean("airPurifierOn", false))
                    .flatMap(ret -> getModel().getMachineController().updateAirPurifierFan())
                    .subscribe(fan -> {}, LogHelper::log);
        }
        if (body.has("airPurifierSpeed") && getModel().getMachineController().isAirPurifierReady()) {
            getModel().getSlaveComputer()
                    .setAirPurifierFanSpeedLevel(body.optInt("airPurifierSpeed", 1))
                    .flatMap(ret -> getModel().getMachineController().updateAirPurifierFan())
                    .subscribe(fan -> {}, LogHelper::log);
        }
        if (body.has("laserPower")) {
            float power = (float) body.optDouble("laserPower", 100);
            boolean isPrinting = MachinePrintJobState.isStatePrinting(
                    getModel().getPrintController().getPrintJobState().getValue());
            if (isPrinting) {
                getModel().getRemoteController().overrideLaserPower(power);
            } else {
                getModel().getSlaveComputer().sendGcode("M3 P" + power)
                        .subscribe(res -> {}, LogHelper::log);
            }
        }
        if (body.has("laserCrosshair")) {
            boolean active = body.optBoolean("laserCrosshair", false);
            getModel().getSlaveComputer().sendGcode(active ? "M2002 T3 P1" : "M2002 T3 P0")
                    .subscribe(res -> {}, LogHelper::log);
        }
        if (body.has("origin")) {
            String op = body.optString("origin", "");
            FabPacketContent.CoordinateSystem cs = getModel().getMachineController().updateCoordinateSystem().blockingFirst();
            if (!cs.homed) {
                try {
                    response.setStatus(StatusCode.SC_CONFLICT);
                    response.setBody(new JsonBody(new JSONObject().put("error", "Machine is not homed")));
                } catch (JSONException e) {
                    LogHelper.log(e);
                }
                return;
            }
            if (getModel().getMachineController().getCoordinateID() != 1
                    || !getModel().getMachineController().isCoordinateAligned()) {
                getModel().getMachineController().updateCoordinateSystem(1).blockingFirst();
            }
            if ("goto".equals(op)) {
                float currentZ = (float) getModel().getMachineController().getMachineStatus().z;
                if (currentZ > 0) {
                    getModel().getSlaveComputer().sendGcode("G0 X0 Y0 F3000")
                            .flatMap(res -> getModel().getSlaveComputer().sendGcode("G0 Z0 F1800"))
                            .blockingFirst();
                } else {
                    getModel().getSlaveComputer().sendGcode("G0 Z0 F1800")
                            .flatMap(res -> getModel().getSlaveComputer().sendGcode("G0 X0 Y0 F3000"))
                            .blockingFirst();
                }
            } else {
                int flag = "xy".equals(op) ? ISlaveComputer.FLAG_XY
                        : "z".equals(op) ? ISlaveComputer.FLAG_Z
                        : "xyz".equals(op) ? ISlaveComputer.FLAG_XYZ : 0;
                if (flag == 0) {
                    response.setStatus(StatusCode.SC_BAD_REQUEST);
                    return;
                }
                getModel().getSlaveComputer().setPosition(0, 0, 0, flag)
                        .flatMap(r -> getModel().getMachineController().updateCoordinateSystem())
                        .blockingFirst();
            }
        }
        response.setStatus(StatusCode.SC_NO_CONTENT);
    }

    private JSONObject readJsonBody(HttpRequest request) {
        try {
            BufferedReader reader = new BufferedReader(new InputStreamReader(request.getBody().stream(), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) sb.append(line);
            return sb.length() > 0 ? new JSONObject(sb.toString()) : new JSONObject();
        } catch (Exception e) {
            return new JSONObject();
        }
    }
}
