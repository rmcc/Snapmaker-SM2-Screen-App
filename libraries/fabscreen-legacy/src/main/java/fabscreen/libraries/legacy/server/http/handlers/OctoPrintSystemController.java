package fabscreen.libraries.legacy.server.http.handlers;

import com.yanzhenjie.andserver.annotation.GetMapping;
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
import fabscreen.libraries.legacy.lib.LogHelper;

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
    void postLogin(HttpResponse response) {
        try {
            JSONObject user = new JSONObject();
            user.put("name", "snapmaker");
            user.put("active", true);
            user.put("admin", true);
            user.put("user", true);
            user.put("session", "sm2-session");
            user.put("_is_external_client", false);
            user.put("permissions", buildPermissions());

            response.setHeader("Set-Cookie", "session=sm2-session; Path=/; HttpOnly");
            response.setStatus(StatusCode.SC_OK);
            response.setBody(new JsonBody(user));
        } catch (JSONException e) {
            LogHelper.log(e);
        }
    }

    @GetMapping("/api/currentuser")
    void getCurrentUser(HttpResponse response) {
        try {
            JSONObject user = new JSONObject();
            user.put("name", "snapmaker");
            user.put("active", true);
            user.put("admin", true);
            user.put("user", true);
            user.put("_is_external_client", false);
            user.put("permissions", buildPermissions());
            response.setStatus(StatusCode.SC_OK);
            response.setBody(new JsonBody(user));
        } catch (JSONException e) {
            LogHelper.log(e);
        }
    }

    @GetMapping("/api/server")
    void getServerStatus(HttpResponse response) {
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

    @GetMapping("/api/printer/sd")
    void getSdState(HttpResponse response) {
        try {
            response.setStatus(StatusCode.SC_OK);
            response.setBody(new JsonBody(new JSONObject().put("ready", true)));
        } catch (JSONException e) {
            LogHelper.log(e);
        }
    }

    @PostMapping("/api/printer/sd")
    void postSdCommand(HttpResponse response) {
        response.setStatus(StatusCode.SC_NO_CONTENT);
    }

    @GetMapping("/api/printerprofiles")
    void getPrinterProfiles(HttpResponse response) {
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
    void getSettings(HttpResponse response) {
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
    void getSystemCommands(HttpResponse response) {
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
    void getSystemInfo(HttpResponse response) {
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
    void getCustomCommands(HttpResponse response) {
        try {
            response.setStatus(StatusCode.SC_OK);
            response.setBody(new JsonBody(new JSONObject().put("controls", new JSONArray())));
        } catch (JSONException e) {
            LogHelper.log(e);
        }
    }

    @GetMapping("/plugin/pluginmanager/plugins/versions")
    void getPluginVersions(HttpResponse response) {
        response.setStatus(StatusCode.SC_OK);
        response.setBody(new JsonBody(new JSONObject()));
    }

    @GetMapping("/api/snapmaker/addons")
    void getAddons(HttpResponse response) {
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

            JSONObject res = new JSONObject();
            res.put("enclosureReady", encReady);
            res.put("enclosureLed", getModel().getMachineController().getEnclosureLed());
            res.put("enclosureFan", getModel().getMachineController().getEnclosureFan());
            res.put("enclosureDoorOpen", getModel().getMachineController().isEnclosureOpen());
            res.put("airPurifierReady", purReady);
            res.put("airPurifierOn", getModel().getMachineController().isAirPurifierFanOn());
            res.put("airPurifierSpeed", getModel().getMachineController().getAirPurifierFanSpeed());
            response.setStatus(StatusCode.SC_OK);
            response.setBody(new JsonBody(res));
        } catch (JSONException e) {
            LogHelper.log(e);
        }
    }

    @PostMapping("/api/snapmaker/addons")
    void setAddons(HttpRequest request, HttpResponse response) {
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
