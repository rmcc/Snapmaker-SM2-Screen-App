package fabscreen.libraries.legacy.server.http.handlers;

import static fabscreen.libraries.legacy.data.remote.SessionManager.NULL_SESSION;

import android.util.Base64;
import android.content.Intent;
import com.alibaba.android.arouter.launcher.ARouter;
import com.yanzhenjie.andserver.annotation.DeleteMapping;
import com.yanzhenjie.andserver.annotation.GetMapping;
import com.yanzhenjie.andserver.annotation.PathVariable;
import com.yanzhenjie.andserver.annotation.PostMapping;
import com.yanzhenjie.andserver.annotation.RestController;
import com.yanzhenjie.andserver.framework.body.FileBody;
import com.yanzhenjie.andserver.framework.body.StreamBody;
import com.yanzhenjie.andserver.framework.body.JsonBody;
import com.yanzhenjie.andserver.http.HttpRequest;
import com.yanzhenjie.andserver.http.HttpResponse;
import com.yanzhenjie.andserver.util.StatusCode;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.FileReader;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import fabscreen.libraries.legacy.BaseApplication;
import fabscreen.libraries.legacy.data.Constants;
import fabscreen.libraries.legacy.data.ISlaveComputer;
import fabscreen.libraries.legacy.data.Model;
import fabscreen.libraries.legacy.data.MachineController;
import fabscreen.libraries.legacy.data.print.MachinePrintJobState;
import fabscreen.libraries.legacy.lib.LogHelper;
import fabscreen.libraries.legacy.lib.file.FabLocalFile;
import fabscreen.libraries.legacy.lib.file.IFile;
import fabscreen.libraries.legacy.lib.parser.GcodeParser;
import fabscreen.libraries.legacy.lib.parser.IGcodeParser;
import fabscreen.libraries.legacy.route.RoutePath;
import fabscreen.libraries.legacy.server.http.OctoPrintAuthManager;
import io.reactivex.Observable;
import io.reactivex.android.schedulers.AndroidSchedulers;
import io.reactivex.disposables.CompositeDisposable;
import io.reactivex.disposables.Disposable;

@RestController
public class OctoPrintFilesController extends BaseRequestHandler {
    private final CompositeDisposable mDisposable = new CompositeDisposable();

    @GetMapping("/api/files")
    void listAllFiles(HttpRequest request, HttpResponse response) {
        if (!OctoPrintAuthManager.ensureAuthorized(request, response)) return;
        respondWithFileList(getModel(), OctoPrintAuthManager.extractApiKey(request), response);
    }

    static void respondWithFileList(Model model, String apiKey, HttpResponse response) {
        try {
            File dir = model.getFilesDir();
            File[] files = dir != null ? dir.listFiles() : null;
            JSONArray fileArray = new JSONArray();
            long totalBytes = 0;

            if (files != null) {
                for (File f : files) {
                    if (f.isFile() && isSupportedFile(f.getName())) {
                        fileArray.put(buildFileJson(f, apiKey));
                        totalBytes += f.length();
                    }
                }
            }

            JSONObject res = new JSONObject();
            res.put("files", fileArray);
            res.put("free", dir != null ? dir.getFreeSpace() : 0L);
            res.put("total", dir != null ? dir.getTotalSpace() : totalBytes);
            response.setStatus(StatusCode.SC_OK);
            response.setBody(new JsonBody(res));
        } catch (JSONException e) {
            LogHelper.log(e);
        }
    }

    @GetMapping("/api/files/local/{filename}")
    void getFileInfo(@PathVariable("filename") String filename, HttpRequest request, HttpResponse response) {
        if (!OctoPrintAuthManager.ensureAuthorized(request, response)) return;
        File target = new File(getModel().getFilesDir(), filename);
        if (!target.exists() || !target.isFile()) {
            response.setStatus(StatusCode.SC_NOT_FOUND);
            return;
        }
        if ("true".equals(request.getParameter("download"))) {
            response.setStatus(StatusCode.SC_OK);
            response.setBody(new FileBody(target));
            return;
        }
        try {
            response.setStatus(StatusCode.SC_OK);
            response.setBody(new JsonBody(buildFileJson(target, OctoPrintAuthManager.extractApiKey(request))));
        } catch (JSONException e) {
            LogHelper.log(e);
        }
    }

    @GetMapping("/api/files/local/{filename}/thumbnail")
    void getFileThumbnail(@PathVariable("filename") String filename, HttpRequest request, HttpResponse response) {
        if (!OctoPrintAuthManager.ensureAuthorized(request, response)) return;
        File target = new File(getModel().getFilesDir(), filename);
        if (!target.exists() || !target.isFile()) {
            response.setStatus(StatusCode.SC_NOT_FOUND);
            return;
        }
        String bestB64 = null;
        String bestMime = "image/png";
        StringBuilder block = null;
        String blockMime = "image/png";
        try (BufferedReader br = new BufferedReader(new FileReader(target), 16384)) {
            String line;
            int linesRead = 0;
            while ((line = br.readLine()) != null && linesRead++ < 2500) {
                int len = line.length();
                int s = 0;
                while (s < len && line.charAt(s) <= ' ') s++;
                if (s == len) continue;
                if (line.charAt(s) != ';') {
                    break;
                }
                if (line.startsWith(";Header End", s)) break;
                if (block != null) {
                    if (line.startsWith("; thumbnail end", s) || line.startsWith("; thumbnail_JPG end", s)) {
                        if (bestB64 == null || block.length() > bestB64.length()) {
                            bestB64 = block.toString();
                            bestMime = blockMime;
                        }
                        block = null;
                    } else {
                        int bStart = s + 1;
                        while (bStart < len && line.charAt(bStart) <= ' ') bStart++;
                        int bEnd = len;
                        while (bEnd > bStart && line.charAt(bEnd - 1) <= ' ') bEnd--;
                        block.append(line, bStart, bEnd);
                    }
                    continue;
                }
                if (line.startsWith(";thumbnail:", s)) {
                    int comma = line.indexOf(',', s + 11);
                    if (comma > 0) {
                        bestB64 = line.substring(comma + 1).trim();
                        bestMime = line.indexOf("image/jpeg", s + 11) > 0 ? "image/jpeg" : "image/png";
                        break;
                    }
                } else if (line.startsWith("; thumbnail begin", s) || line.startsWith("; thumbnail_JPG begin", s)) {
                    block = new StringBuilder(32768);
                    blockMime = line.startsWith("; thumbnail_JPG", s) ? "image/jpeg" : "image/png";
                }
            }
            if (bestB64 != null && !bestB64.isEmpty()) {
                byte[] imgBytes = Base64.decode(bestB64, Base64.DEFAULT);
                response.setStatus(StatusCode.SC_OK);
                response.setHeader("Content-Type", bestMime);
                response.setHeader("Cache-Control", "public, max-age=86400");
                response.setBody(new StreamBody(new ByteArrayInputStream(imgBytes), imgBytes.length));
                return;
            }
        } catch (Exception e) {
            LogHelper.log(e);
        }
        response.setStatus(StatusCode.SC_NOT_FOUND);
    }

    @PostMapping("/api/files/local/{filename}")
    void selectOrPrintFile(@PathVariable("filename") String filename, HttpRequest request, HttpResponse response) {
        if (!OctoPrintAuthManager.ensureAuthorized(request, response)) return;
        File target = new File(getModel().getFilesDir(), filename);
        if (!target.exists() || !target.isFile()) {
            response.setStatus(StatusCode.SC_NOT_FOUND);
            return;
        }

        JSONObject body = readJsonBody(request);
        String cmd = body.optString("command", "");
        boolean print = body.optBoolean("print", false);

        if (!"select".equals(cmd)) {
            response.setStatus(StatusCode.SC_BAD_REQUEST);
            return;
        }

        if (!print) {
            getModel().getWorkspace().setRemotePrintToWorkSpace(target);
            response.setStatus(StatusCode.SC_NO_CONTENT);
            return;
        }

        if (getModel().getMachineController().isEmergencyStopTriggered()) {
            response.setStatus(StatusCode.SC_CONFLICT);
            return;
        }

        int machineStatus = getModel().getMachineController().getMachineStatus().printerStatus;
        boolean jobPrinting = MachinePrintJobState.isStatePrinting(
                getModel().getPrintController().getPrintJobState().getValue());
        if ((machineStatus == 3 || machineStatus == 4) && jobPrinting) {
            response.setStatus(StatusCode.SC_CONFLICT);
            return;
        }

        MachineController.WorkType workType = getModel().getMachineController().getWorkType();
        if (!isFileCompatibleWithWorkType(target.getName(), workType)) {
            response.setStatus(StatusCode.SC_CONFLICT);
            return;
        }

        if (workType != MachineController.WorkType.FDM) {
            final String targetName = target.getAbsolutePath();
            String mode = body.optString("laserMode", "screen");
            if (workType != MachineController.WorkType.LASER || "screen".equals(mode)) {
                AndroidSchedulers.mainThread().scheduleDirect(() ->
                    ARouter.getInstance().build(RoutePath.PREVIEW_ACTIVITY)
                        .withString("file_path", targetName)
                        .withBoolean("is_local", true)
                        .withFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        .navigation(BaseApplication.getInstance().getViewSub().getContext()));
                response.setStatus(StatusCode.SC_NO_CONTENT);
                return;
            }
            if (!focusLaserAndSetOrigin((float) body.optDouble("thickness", 0), response)) return;
            File wsFile = new File(getModel().getWorkspace().getWorkspaceDir(), target.getName());
            if (!copyToWorkspace(target, wsFile)) { response.setStatus(StatusCode.SC_INTERNAL_SERVER_ERROR); return; }
            target = wsFile;
        }

        if (getModel().getRemoteController().getRemotePageFlag()) {
            getModel().getRemoteController().setCurrentSession(NULL_SESSION);
        }
        getModel().getRemoteController().connectPrintController();

        int fileType = workType == MachineController.WorkType.LASER ? Constants.FILE_TYPE_LASER
                : (workType == MachineController.WorkType.CNC ? Constants.FILE_TYPE_CNC : Constants.FILE_TYPE_3DP);

        CountDownLatch latch = new CountDownLatch(1);
        IFile iFile = new FabLocalFile(target);
        getModel().getRemoteController().setFile(iFile);
        getModel().getRemoteController().setFileType(fileType);
        getModel().getRemoteController().setFileName(target.getName());
        getModel().getWorkspace().setPrintSource(Constants.PRINT_SOURCE_LUBAN);
        getModel().getWorkspace().setRemotePrintToWorkSpace(target);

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

    private boolean focusLaserAndSetOrigin(float thickness, HttpResponse response) {
        int head = getModel().getMachineController().getHeadType();
        boolean isLaserHead = head == Constants.HEAD_LASER || head == Constants.HEAD_LASER_10W
                || head == Constants.HEAD_LASER_20W || head == Constants.HEAD_LASER_40W
                || head == Constants.HEAD_LASER_2W_IR;
        if (!isLaserHead) {
            response.setStatus(StatusCode.SC_CONFLICT);
            return false;
        }
        /* This is a catch-22 I think. isHomed only returns a flag set by updateCoordinateSystem, not
         * actual controller assurance of homing status
        if (!getModel().getMachineController().isHomed()) {
            try {
                response.setBody(new JsonBody(new JSONObject().put("code", 409).put("error", "Machine is not homed")));
            } catch (JSONException ignored) {}
            response.setStatus(StatusCode.SC_CONFLICT);
            return false;
        }*/
        float laserPlatformZ = getModel().getPreferences().getLaserPlatformZ();
        boolean usesPlatformZ = (head == Constants.HEAD_LASER_10W || head == Constants.HEAD_LASER_2W_IR);
        if (usesPlatformZ && laserPlatformZ <= 0f) {
            try {
                response.setBody(new JsonBody(new JSONObject().put("code", 409)
                        .put("error", "Laser platform Z not calibrated; run touchscreen setup once")));
            } catch (JSONException ignored) {}
            response.setStatus(StatusCode.SC_CONFLICT);
            return false;
        }
        getModel().getPreferences().setLaserMaterialThickness(thickness);
        float z = (head == Constants.HEAD_LASER_10W)
                ? (thickness + Constants.LASER_10W_CAMERA_FOCAL_LENGTH + laserPlatformZ)
                : (head == Constants.HEAD_LASER_2W_IR)
                ? (thickness + laserPlatformZ)
                : (thickness + getModel().getMachineController().getLaserFocus());
        CountDownLatch latch = new CountDownLatch(1);
        boolean[] ok = {false};
        Disposable sub = (head != Constants.HEAD_LASER
                ? getModel().getPrintController().getHeaderSecurityStatus().map(s -> s.status == 0)
                : Observable.just(true))
                .flatMap(sec -> sec ? getModel().getMachineController().updateCoordinateSystem(0) : Observable.error(new RuntimeException()))
                .flatMap(r -> getModel().getSlaveComputer().sendGcode(String.format(Locale.US, "G0 Z%.2f F1800", z)))
                .flatMap(r -> getModel().getMachineController().updateCoordinateSystem(1))
                .flatMap(r -> getModel().getSlaveComputer().sendGcode("G0 X0 Y0 F3000"))
                .flatMap(r -> getModel().getSlaveComputer().setPosition(0, 0, 0, ISlaveComputer.FLAG_Z))
                .flatMap(r -> getModel().getMachineController().updateCoordinateSystem())
                .subscribe(r -> { ok[0] = true; latch.countDown(); }, e -> latch.countDown());
        mDisposable.add(sub);
        try { latch.await(15, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        if (!ok[0]) response.setStatus(StatusCode.SC_CONFLICT);
        return ok[0];
    }

    private boolean copyToWorkspace(File src, File dst) {
        try (java.io.FileInputStream in = new java.io.FileInputStream(src);
             java.io.FileOutputStream out = new java.io.FileOutputStream(dst)) {
            byte[] b = new byte[16384];
            for (int n; (n = in.read(b)) != -1; ) out.write(b, 0, n);
            return true;
        } catch (Exception e) { return false; }
    }

    @DeleteMapping("/api/files/local/{filename}")
    void deleteFile(@PathVariable("filename") String filename, HttpRequest request, HttpResponse response) {
        if (!OctoPrintAuthManager.ensureAuthorized(request, response)) return;
        File target = new File(getModel().getFilesDir(), filename);
        if (!target.exists()) {
            response.setStatus(StatusCode.SC_NOT_FOUND);
            return;
        }
        response.setStatus(target.delete() ? StatusCode.SC_NO_CONTENT : StatusCode.SC_CONFLICT);
    }

    private static JSONObject buildFileJson(File f, String apiKey) throws JSONException {
        String thumbUrl = "/api/files/local/" + f.getName() + "/thumbnail" + (apiKey != null && !apiKey.isEmpty() ? "?apikey=" + apiKey : "");
        JSONObject obj = new JSONObject();
        obj.put("name", f.getName());
        obj.put("display", f.getName());
        obj.put("path", f.getName());
        obj.put("type", "machinecode");
        obj.put("typePath", new JSONArray().put("machinecode").put("gcode"));
        obj.put("origin", "local");
        obj.put("size", f.length());
        obj.put("date", f.lastModified() / 1000L);
        obj.put("thumbnail", thumbUrl);
        obj.put("refs", new JSONObject()
                .put("resource", "/api/files/local/" + f.getName())
                .put("download", "/api/files/local/" + f.getName() + "?download=true")
                .put("thumbnail", thumbUrl));
        return obj;
    }

    private static boolean isSupportedFile(String name) {
        String lower = name.toLowerCase();
        return lower.endsWith(".gcode") || lower.endsWith(".gco") || lower.endsWith(".g")
                || lower.endsWith(".nc") || lower.endsWith(".cnc");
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

    static boolean isFileCompatibleWithWorkType(String name, MachineController.WorkType workType) {
        String lower = name.toLowerCase();
        boolean isCncOrLaserExt = lower.endsWith(".nc") || lower.endsWith(".cnc");
        if (workType == MachineController.WorkType.FDM) {
            return !isCncOrLaserExt;
        }
        return isCncOrLaserExt || lower.endsWith(".gcode") || lower.endsWith(".gco") || lower.endsWith(".g");
    }
}
