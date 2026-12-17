package fabscreen.libraries.legacy.server.http.handlers;

import static fabscreen.libraries.legacy.data.remote.SessionManager.NULL_SESSION;

import android.content.Intent;
import com.alibaba.android.arouter.launcher.ARouter;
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
import java.io.File;
import java.io.InputStreamReader;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import fabscreen.libraries.legacy.BaseApplication;
import fabscreen.libraries.legacy.data.Constants;
import fabscreen.libraries.legacy.data.MachineController;
import fabscreen.libraries.legacy.data.print.MachinePrintJobState;
import fabscreen.libraries.legacy.data.serial.fabpacket.FabPacketContent;
import fabscreen.libraries.legacy.lib.LogHelper;
import fabscreen.libraries.legacy.lib.file.FabLocalFile;
import fabscreen.libraries.legacy.lib.file.IFile;
import fabscreen.libraries.legacy.lib.parser.GcodeParser;
import fabscreen.libraries.legacy.lib.parser.IGcodeParser;
import fabscreen.libraries.legacy.route.RoutePath;
import fabscreen.libraries.legacy.server.http.OctoPrintAuthManager;
import fabscreen.libraries.legacy.server.http.SockJsWebSocketProxy;
import io.reactivex.Observable;
import io.reactivex.android.schedulers.AndroidSchedulers;
import io.reactivex.disposables.CompositeDisposable;
import io.reactivex.disposables.Disposable;

@RestController
public class OctoPrintController extends BaseRequestHandler {
    private final CompositeDisposable mDisposable = new CompositeDisposable();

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

    @GetMapping("/api/connection")
    void getConnection(HttpRequest request, HttpResponse response) {
        if (!OctoPrintAuthManager.ensureAuthorized(request, response)) return;
        try {
            JSONObject current = new JSONObject();
            current.put("state", "Operational");
            current.put("port", "UART");
            current.put("baudrate", 115200);
            current.put("printerProfile", "_default");

            JSONObject options = new JSONObject();
            options.put("ports", new JSONArray().put("UART"));
            options.put("baudrates", new JSONArray().put(115200));
            options.put("printerProfiles", new JSONArray().put(
                    new JSONObject().put("id", "_default").put("name", "Snapmaker 2.0")));

            JSONObject res = new JSONObject();
            res.put("current", current);
            res.put("options", options);
            response.setStatus(StatusCode.SC_OK);
            response.setBody(new JsonBody(res));
        } catch (JSONException e) {
            LogHelper.log(e);
        }
    }

    @PostMapping("/api/connection")
    void postConnection(HttpRequest request, HttpResponse response) {
        if (!OctoPrintAuthManager.ensureAuthorized(request, response)) return;
        JSONObject body = readJsonBody(request);
        String cmd = body.optString("command", "connect");
        if ("connect".equals(cmd) || "disconnect".equals(cmd) || "fake_ack".equals(cmd)) {
            response.setStatus(StatusCode.SC_NO_CONTENT);
        } else {
            response.setStatus(StatusCode.SC_BAD_REQUEST);
        }
    }

    @GetMapping("/api/printer")
    void getPrinterState(HttpRequest request, HttpResponse response) {
        if (!OctoPrintAuthManager.ensureAuthorized(request, response)) return;
        try {
            FabPacketContent.MachineStatus status = getModel().getMachineController().getMachineStatus();
            MachinePrintJobState jobState = getModel().getPrintController().getPrintJobState();
            boolean isPaused = jobState == MachinePrintJobState.PRINT_JOB_STATE_PAUSED;
            boolean isPrinting = !isPaused && MachinePrintJobState.isStatePrinting(jobState.getValue());
            boolean isError = getModel().getMachineController().isEmergencyStopTriggered();

            JSONObject flags = new JSONObject();
            flags.put("operational", !isError);
            flags.put("paused", isPaused);
            flags.put("printing", isPrinting);
            flags.put("cancelling", jobState == MachinePrintJobState.PRINT_JOB_STATE_STOPPING);
            flags.put("pausing", jobState == MachinePrintJobState.PRINT_JOB_STATE_PAUSING);
            flags.put("sdReady", true);
            flags.put("error", isError);
            flags.put("ready", !isPrinting && !isPaused && !isError);
            flags.put("closedOrError", isError);

            JSONObject state = new JSONObject();
            state.put("text", isError ? "Error" : (isPaused ? "Paused" : (isPrinting ? "Printing" : "Operational")));
            state.put("flags", flags);

            JSONObject temps = new JSONObject();
            temps.put("tool0", new JSONObject()
                    .put("actual", status.headTemperature)
                    .put("target", status.headTargetTemperature)
                    .put("offset", 0));
            if (getModel().getMachineController().getHeadType() == Constants.HEAD_3DP_DUAL_EXTRUDER) {
                temps.put("tool1", new JSONObject()
                        .put("actual", status.extruder1Temperature)
                        .put("target", status.extruder1TargetTemperature)
                        .put("offset", 0));
            }
            temps.put("bed", new JSONObject()
                    .put("actual", status.bedTemperature)
                    .put("target", status.bedTargetTemperature)
                    .put("offset", 0));

            JSONObject res = new JSONObject();
            res.put("state", state);
            res.put("temperature", temps);
            res.put("sd", new JSONObject().put("ready", true));
            response.setStatus(StatusCode.SC_OK);
            response.setBody(new JsonBody(res));
        } catch (JSONException e) {
            LogHelper.log(e);
        }
    }

    @GetMapping("/api/job")
    void getJob(HttpRequest request, HttpResponse response) {
        if (!OctoPrintAuthManager.ensureAuthorized(request, response)) return;
        try {
            MachinePrintJobState jobState = getModel().getPrintController().getPrintJobState();
            boolean isPaused = jobState == MachinePrintJobState.PRINT_JOB_STATE_PAUSED;
            boolean isPrinting = !isPaused && MachinePrintJobState.isStatePrinting(jobState.getValue());
            boolean active = isPrinting || isPaused;

            String rawFileName = active ? getModel().getWorkspace().getFileName() : null;
            String fileName = rawFileName != null ? new File(rawFileName).getName() : null;
            long[] fileMeta = SockJsWebSocketProxy.getJobFileMeta(getModel(), active, fileName);
            long fileSize = fileMeta[0];
            long fileDate = fileMeta[1];
            float estTime = active ? getModel().getWorkspace().getEstimatedTime() : 0f;
            float p = active ? Math.max(0f, Math.min(1.0f, getModel().getPrintController().getProgress())) : 0f;
            int elapsed = active ? getModel().getPrintController().getTickCounter().getCount() : 0;
            int remaining = active ? (int) ((1 - p) * elapsed + (1 - p) * (1 - p) * estTime) : 0;
            long filePos = (active && fileSize > 0) ? (long) (p * fileSize) : 0L;

            JSONObject fileObj = new JSONObject();
            fileObj.put("name", fileName != null ? fileName : JSONObject.NULL);
            fileObj.put("path", fileName != null ? fileName : JSONObject.NULL);
            fileObj.put("display", fileName != null ? fileName : JSONObject.NULL);
            fileObj.put("origin", "local");
            fileObj.put("size", (active && fileSize > 0) ? fileSize : JSONObject.NULL);
            fileObj.put("date", (active && fileDate > 0) ? fileDate : JSONObject.NULL);

            JSONObject job = new JSONObject();
            job.put("file", fileObj);
            job.put("estimatedPrintTime", estTime);
            job.put("averagePrintTime", JSONObject.NULL);
            job.put("lastPrintTime", JSONObject.NULL);
            job.put("filament", new JSONObject().put("tool0", new JSONObject().put("length", 0).put("volume", 0)));
            job.put("user", "snapmaker");

            JSONObject progress = new JSONObject();
            progress.put("completion", active ? (p * 100.0f) : JSONObject.NULL);
            progress.put("filepos", active ? filePos : JSONObject.NULL);
            progress.put("printTime", active ? elapsed : JSONObject.NULL);
            progress.put("printTimeLeft", active ? remaining : JSONObject.NULL);

            JSONObject res = new JSONObject();
            res.put("job", job);
            res.put("progress", progress);
            res.put("state", isPaused ? "Paused" : (isPrinting ? "Printing" : "Operational"));
            response.setStatus(StatusCode.SC_OK);
            response.setBody(new JsonBody(res));
        } catch (JSONException e) {
            LogHelper.log(e);
        }
    }

    @PostMapping("/api/job")
    void handleJobCommand(HttpRequest request, HttpResponse response) {
        if (!OctoPrintAuthManager.ensureAuthorized(request, response)) return;
        JSONObject body = readJsonBody(request);
        String cmd = body.optString("command", "");
        String action = body.optString("action", "");

        if ("pause".equals(cmd)) {
            MachinePrintJobState state = getModel().getPrintController().getPrintJobState();
            boolean currentlyPaused = state == MachinePrintJobState.PRINT_JOB_STATE_PAUSED;
            if ("resume".equals(action) || ("toggle".equals(action) && currentlyPaused)) {
                if (getModel().getMachineController().isFilamentOut()) {
                    getModel().getMachineController().clearFilamentOutFlag();
                }
                runControllerAction(getModel().getRemoteController().resume(), response);
            } else {
                runControllerAction(getModel().getRemoteController().pause(), response);
            }
        } else if ("cancel".equals(cmd)) {
            runControllerAction(getModel().getRemoteController().stop(), response);
        } else if ("start".equals(cmd) || "restart".equals(cmd)) {
            IFile current = getModel().getWorkspace().getPrintFile();
            if (current == null || !current.exists()) {
                response.setStatus(StatusCode.SC_CONFLICT);
                return;
            }
            if (getModel().getRemoteController().getRemotePageFlag()) {
                getModel().getRemoteController().setCurrentSession(NULL_SESSION);
            }
            getModel().getRemoteController().connectPrintController();
            startWorkspaceFile(new File(current.getPath()), response);
        } else {
            response.setStatus(StatusCode.SC_BAD_REQUEST);
        }
    }
    @PostMapping("/api/printer/command")
    void sendCommands(HttpRequest request, HttpResponse response) {
        if (!OctoPrintAuthManager.ensureAuthorized(request, response)) return;
        JSONObject body = readJsonBody(request);
        JSONArray commands = body.optJSONArray("commands");
        if (commands == null) {
            String single = body.optString("command", "");
            if (single.isEmpty()) {
                response.setStatus(StatusCode.SC_BAD_REQUEST);
                return;
            }
            commands = new JSONArray().put(single);
        }

        for (int i = 0; i < commands.length(); i++) {
            String gcode = commands.optString(i, "").trim();
            if (!gcode.isEmpty()) {
                sendSingleGcodeSync(gcode);
            }
        }
        response.setStatus(StatusCode.SC_NO_CONTENT);
    }

    @PostMapping("/api/printer/tool")
    void controlTool(HttpRequest request, HttpResponse response) {
        if (!OctoPrintAuthManager.ensureAuthorized(request, response)) return;
        if (getModel().getMachineController().getWorkType() != MachineController.WorkType.FDM) {
            response.setStatus(StatusCode.SC_CONFLICT);
            return;
        }
        JSONObject body = readJsonBody(request);
        String cmd = body.optString("command", "");
        boolean isPrinting = MachinePrintJobState.isStatePrinting(getModel().getPrintController().getPrintJobState().getValue());

        if ("target".equals(cmd)) {
            JSONObject targets = body.optJSONObject("targets");
            if (targets == null) {
                response.setStatus(StatusCode.SC_BAD_REQUEST);
                return;
            }
            if (targets.has("tool0")) {
                float t0 = (float) targets.optDouble("tool0", 0);
                if (isPrinting) getModel().getRemoteController().overrideNozzleTemperature(0, t0);
                else sendSingleGcodeSync("M104 T0 S" + t0);
            }
            if (targets.has("tool1")) {
                float t1 = (float) targets.optDouble("tool1", 0);
                if (isPrinting) getModel().getRemoteController().overrideNozzleTemperature(1, t1);
                else sendSingleGcodeSync("M104 T1 S" + t1);
            }
            response.setStatus(StatusCode.SC_NO_CONTENT);
        } else if ("extrude".equals(cmd)) {
            if (isPrinting) {
                response.setStatus(StatusCode.SC_CONFLICT);
                return;
            }
            int amount = body.optInt("amount", 0);
            int speed = body.optInt("speed", 150);
            sendSingleGcodeSync("G91");
            sendSingleGcodeSync("G1 E" + amount + " F" + speed);
            sendSingleGcodeSync("G90");
            response.setStatus(StatusCode.SC_NO_CONTENT);
        } else if ("offset".equals(cmd)) {
          response.setStatus(StatusCode.SC_NO_CONTENT);
        } else {
            response.setStatus(StatusCode.SC_BAD_REQUEST);
        }
    }

    @PostMapping("/api/printer/bed")
    void controlBed(HttpRequest request, HttpResponse response) {
        if (!OctoPrintAuthManager.ensureAuthorized(request, response)) return;
        if (getModel().getMachineController().getWorkType() != MachineController.WorkType.FDM) {
            response.setStatus(StatusCode.SC_CONFLICT);
            return;
        }
        JSONObject body = readJsonBody(request);
        if ("target".equals(body.optString("command", ""))) {
            float target = (float) body.optDouble("target", 0);
            boolean isPrinting = MachinePrintJobState.isStatePrinting(getModel().getPrintController().getPrintJobState().getValue());
            if (isPrinting) getModel().getRemoteController().overrideHeatedBedTemperature(target);
            else sendSingleGcodeSync("M140 S" + target);
            response.setStatus(StatusCode.SC_NO_CONTENT);
        } else if ("offset".equals(body.optString("command", ""))) {
          response.setStatus(StatusCode.SC_NO_CONTENT);
        } else {
            response.setStatus(StatusCode.SC_BAD_REQUEST);
        }
    }

    @PostMapping("/api/printer/printhead")
    void controlPrinthead(HttpRequest request, HttpResponse response) {
        if (!OctoPrintAuthManager.ensureAuthorized(request, response)) return;
        if (getModel().getMachineController().isEmergencyStopTriggered()) {
            response.setStatus(StatusCode.SC_CONFLICT);
            return;
        }
        boolean isPrinting = MachinePrintJobState.isStatePrinting(
                getModel().getPrintController().getPrintJobState().getValue());
        if (isPrinting) {
            response.setStatus(StatusCode.SC_CONFLICT);
            return;
        }

        JSONObject body = readJsonBody(request);
        String cmd = body.optString("command", "");
        if ("home".equals(cmd)) {
            JSONArray axes = body.optJSONArray("axes");
            StringBuilder gcode = new StringBuilder("G28");
            if (axes != null) {
                for (int i = 0; i < axes.length(); i++) {
                    gcode.append(" ").append(axes.optString(i, "").toUpperCase());
                }
            }
            boolean isNotFdm = getModel().getMachineController().getWorkType() != MachineController.WorkType.FDM;
            if (isNotFdm) {
                getModel().getMachineController().updateCoordinateSystem(0).blockingFirst();
            }
            sendSingleGcodeSync(gcode.toString());
            if (isNotFdm) {
                getModel().getMachineController().updateCoordinateSystem(1).blockingFirst();
            }
            response.setStatus(StatusCode.SC_NO_CONTENT);
        } else if ("jog".equals(cmd)) {
            int speed = body.optInt("speed", 1500);
            StringBuilder move = new StringBuilder("G0 F").append(speed);
            if (body.has("x")) move.append(" X").append(body.optDouble("x"));
            if (body.has("y")) move.append(" Y").append(body.optDouble("y"));
            if (body.has("z")) move.append(" Z").append(body.optDouble("z"));
            sendSingleGcodeSync("G91");
            sendSingleGcodeSync(move.toString());
            sendSingleGcodeSync("G90");
            response.setStatus(StatusCode.SC_NO_CONTENT);
        } else {
            response.setStatus(StatusCode.SC_BAD_REQUEST);
        }
    }

    @GetMapping("/api/printer/tool")
    void getToolState(HttpRequest request, HttpResponse response) {
        if (!OctoPrintAuthManager.ensureAuthorized(request, response)) return;
        try {
            FabPacketContent.MachineStatus status = getModel().getMachineController().getMachineStatus();
            JSONObject temps = new JSONObject();
            temps.put("tool0", new JSONObject()
                    .put("actual", status.headTemperature)
                    .put("target", status.headTargetTemperature)
                    .put("offset", 0));
            if (getModel().getMachineController().getHeadType() == Constants.HEAD_3DP_DUAL_EXTRUDER) {
                temps.put("tool1", new JSONObject()
                        .put("actual", status.extruder1Temperature)
                        .put("target", status.extruder1TargetTemperature)
                        .put("offset", 0));
            }
            response.setStatus(StatusCode.SC_OK);
            response.setBody(new JsonBody(temps));
        } catch (JSONException e) {
            LogHelper.log(e);
        }
    }

    @GetMapping("/api/printer/bed")
    void getBedState(HttpRequest request, HttpResponse response) {
        if (!OctoPrintAuthManager.ensureAuthorized(request, response)) return;
        try {
            FabPacketContent.MachineStatus status = getModel().getMachineController().getMachineStatus();
            JSONObject res = new JSONObject().put("bed", new JSONObject()
                    .put("actual", status.bedTemperature)
                    .put("target", status.bedTargetTemperature)
                    .put("offset", 0));
            response.setStatus(StatusCode.SC_OK);
            response.setBody(new JsonBody(res));
        } catch (JSONException e) {
            LogHelper.log(e);
        }
    }


    private void runControllerAction(Observable<Integer> action, HttpResponse response) {
        CountDownLatch latch = new CountDownLatch(1);
        Disposable sub = action.subscribe(retCode -> {
            response.setStatus(retCode == 0 ? StatusCode.SC_NO_CONTENT : StatusCode.SC_CONFLICT);
            if (retCode != 0) {
                try {
                    response.setBody(new JsonBody(new JSONObject().put("code", retCode)
                            .put("error", retCode == 203 ? "Enclosure door is open"
                                    : (retCode == 202 ? "Filament runout detected"
                                    : "Action failed (" + retCode + ")"))));
                } catch (JSONException ignored) {}
            }
            latch.countDown();
        }, e -> {
            LogHelper.log(e);
            response.setStatus(StatusCode.SC_INTERNAL_SERVER_ERROR);
            latch.countDown();
        });
        mDisposable.add(sub);
        try { latch.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
    }

    private void sendSingleGcodeSync(String line) {
        SockJsWebSocketProxy.logSerial("Send: " + line);
        CountDownLatch latch = new CountDownLatch(1);
        Disposable sub = getModel().getSlaveComputer().sendGcode(line, true)
                .subscribe(res -> {
                    String content = res != null ? res.getContent() : "";
                    if (content != null && !content.isEmpty()) {
                        for (String respLine : content.split("\n")) {
                            String trimmed = respLine.trim();
                            if (!trimmed.isEmpty()) {
                                SockJsWebSocketProxy.logSerial("Recv: " + trimmed);
                            }
                        }
                    } else {
                        SockJsWebSocketProxy.logSerial("Recv: ok");
                    }
                    latch.countDown();
                }, e -> {
                    LogHelper.log(e);
                    SockJsWebSocketProxy.logSerial("Recv: Error: " + e.getMessage());
                    latch.countDown();
                });
        mDisposable.add(sub);
        try { latch.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        String upper = line.toUpperCase();
        if (upper.startsWith("G28") || upper.startsWith("G53") || upper.startsWith("G54") || upper.startsWith("G92")) {
            Disposable csSub = getModel().getMachineController().updateCoordinateSystem().subscribe(cs -> {}, LogHelper::log);
            mDisposable.add(csSub);
        }
    }

    private void startWorkspaceFile(File file, HttpResponse response) {
        if (getModel().getMachineController().isEmergencyStopTriggered()) {
            response.setStatus(StatusCode.SC_CONFLICT);
            return;
        }
        MachineController.WorkType workType = getModel().getMachineController().getWorkType();
        if (!OctoPrintFilesController.isFileCompatibleWithWorkType(file.getName(), workType)) {
            response.setStatus(StatusCode.SC_CONFLICT);
            return;
        }
        if (workType != MachineController.WorkType.FDM) {
            AndroidSchedulers.mainThread().scheduleDirect(() ->
                ARouter.getInstance().build(RoutePath.PREVIEW_ACTIVITY)
                    .withString("file_path", file.getAbsolutePath())
                    .withBoolean("is_local", true)
                    .withFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .navigation(BaseApplication.getInstance().getViewSub().getContext()));
            response.setStatus(StatusCode.SC_NO_CONTENT);
            return;
        }
        int fileType = workType == MachineController.WorkType.LASER ? Constants.FILE_TYPE_LASER
                : (workType == MachineController.WorkType.CNC ? Constants.FILE_TYPE_CNC : Constants.FILE_TYPE_3DP);

        CountDownLatch latch = new CountDownLatch(1);
        IFile iFile = new FabLocalFile(file);
        getModel().getRemoteController().setFile(iFile);
        getModel().getRemoteController().setFileType(fileType);
        getModel().getRemoteController().setFileName(file.getName());
        getModel().getWorkspace().setPrintSource(Constants.PRINT_SOURCE_LUBAN);
        getModel().getWorkspace().setRemotePrintToWorkSpace(file);

        final IGcodeParser parser = new GcodeParser();
        parser.startParse(iFile, fileType);
        Disposable sub = parser.getParseProgressObservable()
                .throttleLast(100, TimeUnit.MILLISECONDS)
                .distinctUntilChanged()
                .subscribe(progress -> {
                    if (progress == 100) {
                        getModel().getRemoteController().reset();
                        getModel().getRemoteController().setTotalLines(parser.getTotalLinesCount());
                        getModel().getRemoteController().setEstimatedTime(parser.getEstimatedTime());
                        getModel().getWorkspace().setEstimatedTime(parser.getEstimatedTime());
                        getModel().getWorkspace().setFileTotalLineCount(parser.getTotalLinesCount());
                        Disposable startSub = getModel().getRemoteController().start().subscribe(ret -> {
                            response.setStatus(ret == 0 ? StatusCode.SC_NO_CONTENT : StatusCode.SC_CONFLICT);
                            if (ret != 0) {
                                try {
                                    response.setBody(new JsonBody(new JSONObject().put("code", ret)
                                            .put("error", ret == 203 ? "Enclosure door is open"
                                                    : (ret == 202 ? "Filament runout detected"
                                                    : "Start failed (" + ret + ")"))));
                                } catch (JSONException ignored) {}
                            }
                            if (ret == 0) {
                                AndroidSchedulers.mainThread().scheduleDirect(() ->
                                    ARouter.getInstance().build(RoutePath.PRINT_ACTIVITY)
                                        .withFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        .navigation(BaseApplication.getInstance().getViewSub().getContext()),
                                    1000, TimeUnit.MILLISECONDS);
                            }
                            latch.countDown();
                        }, e -> {
                            response.setStatus(StatusCode.SC_INTERNAL_SERVER_ERROR);
                            latch.countDown();
                        });
                        mDisposable.add(startSub);
                    }
                });
        mDisposable.add(sub);
        try { latch.await(15, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
    }
}
