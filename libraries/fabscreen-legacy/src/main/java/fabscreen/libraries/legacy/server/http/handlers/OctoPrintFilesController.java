package fabscreen.libraries.legacy.server.http.handlers;

import static fabscreen.libraries.legacy.data.remote.SessionManager.NULL_SESSION;

import android.content.Intent;
import com.alibaba.android.arouter.launcher.ARouter;
import com.yanzhenjie.andserver.annotation.DeleteMapping;
import com.yanzhenjie.andserver.annotation.GetMapping;
import com.yanzhenjie.andserver.annotation.PathVariable;
import com.yanzhenjie.andserver.annotation.PostMapping;
import com.yanzhenjie.andserver.annotation.RestController;
import com.yanzhenjie.andserver.framework.body.FileBody;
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
import io.reactivex.android.schedulers.AndroidSchedulers;
import io.reactivex.disposables.CompositeDisposable;
import io.reactivex.disposables.Disposable;

@RestController
public class OctoPrintFilesController extends BaseRequestHandler {
    private final CompositeDisposable mDisposable = new CompositeDisposable();

    @GetMapping("/api/files")
    void listAllFiles(HttpRequest request, HttpResponse response) {
        if (!OctoPrintAuthManager.ensureAuthorized(request, response)) return;
        respondWithFileList(getModel(), response);
    }

    static void respondWithFileList(Model model, HttpResponse response) {
        try {
            File dir = model.getFilesDir();
            File[] files = dir != null ? dir.listFiles() : null;
            JSONArray fileArray = new JSONArray();
            long totalBytes = 0;

            if (files != null) {
                for (File f : files) {
                    if (f.isFile() && isSupportedFile(f.getName())) {
                        fileArray.put(buildFileJson(f));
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
            response.setBody(new JsonBody(buildFileJson(target)));
        } catch (JSONException e) {
            LogHelper.log(e);
        }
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
                            AndroidSchedulers.mainThread().scheduleDirect(() ->
                                ARouter.getInstance().build(RoutePath.PRINT_ACTIVITY)
                                    .withFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    .navigation(BaseApplication.getInstance().getViewSub().getContext()),
                                1000, TimeUnit.MILLISECONDS);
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

    private static JSONObject buildFileJson(File f) throws JSONException {
        JSONObject obj = new JSONObject();
        obj.put("name", f.getName());
        obj.put("display", f.getName());
        obj.put("path", f.getName());
        obj.put("type", "machinecode");
        obj.put("typePath", new JSONArray().put("machinecode").put("gcode"));
        obj.put("origin", "local");
        obj.put("size", f.length());
        obj.put("date", f.lastModified() / 1000L);
        obj.put("refs", new JSONObject()
                .put("resource", "/api/files/local/" + f.getName())
                .put("download", "/api/files/local/" + f.getName() + "?download=true"));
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
