package fabscreen.libraries.legacy.server.http.handlers;

import static fabscreen.libraries.legacy.data.remote.SessionManager.NULL_SESSION;

import android.content.Intent;
import android.text.TextUtils;

import com.alibaba.android.arouter.launcher.ARouter;
import com.orhanobut.logger.Logger;
import com.yanzhenjie.andserver.annotation.GetMapping;
import com.yanzhenjie.andserver.annotation.PostMapping;
import com.yanzhenjie.andserver.annotation.RequestParam;
import com.yanzhenjie.andserver.annotation.RestController;
import com.yanzhenjie.andserver.framework.body.JsonBody;
import com.yanzhenjie.andserver.framework.body.StringBody;
import com.yanzhenjie.andserver.http.HttpRequest;
import com.yanzhenjie.andserver.http.HttpResponse;
import com.yanzhenjie.andserver.http.ResponseBody;
import com.yanzhenjie.andserver.http.multipart.MultipartFile;
import com.yanzhenjie.andserver.util.StatusCode;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import fabscreen.libraries.legacy.BaseApplication;
import fabscreen.libraries.legacy.data.Constants;
import fabscreen.libraries.legacy.data.MachineController;
import fabscreen.libraries.legacy.data.print.MachinePrintJobState;
import fabscreen.libraries.legacy.lib.LogHelper;
import fabscreen.libraries.legacy.lib.file.FabLocalFile;
import fabscreen.libraries.legacy.lib.file.IFile;
import fabscreen.libraries.legacy.lib.parser.GcodeParser;
import fabscreen.libraries.legacy.lib.parser.IGcodeParser;
import fabscreen.libraries.legacy.route.RoutePath;
import fabscreen.libraries.legacy.server.http.HTTPEventBus;
import fabscreen.libraries.legacy.server.http.OctoPrintAuthManager;
import fabscreen.libraries.legacy.view.FabConfirm;
import io.reactivex.Observable;
import io.reactivex.android.schedulers.AndroidSchedulers;
import io.reactivex.disposables.CompositeDisposable;
import io.reactivex.disposables.Disposable;
import io.reactivex.subjects.SingleSubject;

@RestController
class OrcaRequestHandler extends BaseRequestHandler {
    private static final String URI_LOCAL_FILE = "/api/files/local";
    private static final String URI_CHECK_VERSION = "/api/version";
    private static final String URI_ROOT = "/";

    CompositeDisposable mDisposable = new CompositeDisposable();

    @GetMapping(path = URI_LOCAL_FILE)
    void listLocalFiles(HttpRequest request, HttpResponse response) {
        if (!OctoPrintAuthManager.ensureAuthorized(request, response)) return;
        OctoPrintFilesController.respondWithFileList(getModel(), OctoPrintAuthManager.extractApiKey(request), response);
    }

    @PostMapping(path = URI_LOCAL_FILE)
    void uploadFile(HttpRequest request, HttpResponse response,
                    @RequestParam(name = "file") MultipartFile file) {
        if (!OctoPrintAuthManager.ensureAuthorized(request, response)) return;
        String isNeedPrint = request.getParameter("print");
        if (isNeedPrint == null) {
            isNeedPrint = "false";
        }
        if (isMachineStatePrinting() && isNeedPrint.equals("true")) {
            Logger.w("Machine is not in idle status");
            response.setStatus(HttpResponse.SC_SERVICE_UNAVAILABLE);
            response.setBody(new StringBody("Machine is not in idle status"));
            return;
        }

        if (file.isEmpty()) {
            Logger.w("Upload file is empty, stop receiving...");
            response.setBody(new StringBody("Empty file body"));
            response.setStatus(HttpResponse.SC_BAD_REQUEST);
            return;
        }

        if (file.getFilename() == null) {
            Logger.w("Upload file name is empty, stop receiving...");
            response.setBody(new StringBody("Empty file name"));
            response.setStatus(HttpResponse.SC_BAD_REQUEST);
            return;
        }

        if (getModel().getMachineController().isEmergencyStopTriggered()) {
            response.setStatus(HttpResponse.SC_SERVICE_UNAVAILABLE);
            response.setBody(new StringBody("Machine is not in idle status"));
            Logger.d("Current in emergency stop state, stop receiving file.");
            return;
        }

        File targetFile = new File(getModel().getFilesDir(), file.getFilename());
        try {
            file.transferTo(targetFile);
            HTTPEventBus.getInstance().onReceiveFile(targetFile);
        } catch (IOException e) {
            response.setStatus(HttpResponse.SC_INTERNAL_SERVER_ERROR);
            response.setBody(new StringBody("Save file failed."));
            LogHelper.log(e);
            return;
        }

        String accept = request.getHeader("Accept");
        if (accept != null && accept.contains("application/json")) {
            try {
                JSONObject localFile = new JSONObject()
                        .put("name", targetFile.getName())
                        .put("path", targetFile.getName())
                        .put("display", targetFile.getName())
                        .put("origin", "local")
                        .put("size", targetFile.length())
                        .put("date", targetFile.lastModified() / 1000L)
                        .put("refs", new JSONObject()
                                .put("resource", "/api/files/local/" + targetFile.getName())
                                .put("download", "/api/files/local/" + targetFile.getName() + "?download=true"));
                JSONObject res = new JSONObject()
                        .put("files", new JSONObject().put("local", localFile))
                        .put("done", true);
                response.setBody(new JsonBody(res));
            } catch (JSONException e) {
                response.setBody(new StringBody("Upload successfully."));
            }
        } else {
            response.setBody(new StringBody("Upload successfully."));
        }

        CountDownLatch countDownLatch = new CountDownLatch(1);
        if (isNeedPrint.equals("true") && getModel().getMachineController().getWorkType() == MachineController.WorkType.FDM) {
            if (getModel().getRemoteController().getRemotePageFlag()) {
                Logger.d("disconnect remote connection for staring print via upload...");
                getModel().getRemoteController().setCurrentSession(NULL_SESSION);
            }
            getModel().getRemoteController().connectPrintController();
            Disposable sub = preparePrint(targetFile).flatMap(result -> {
                if (result) {
                    return startPrint();
                } else {
                    return Observable.just(false);
                }
            }).subscribe(success -> {
                AndroidSchedulers.mainThread().scheduleDirect(this::gotoPrintSilently, 1000, TimeUnit.MILLISECONDS);

                if (success) {
                    response.setStatus(StatusCode.SC_OK);
                } else {
                    response.setBody(new StringBody("Prepare and start print failed, if problem persist, please restart machine and try again."));
                    response.setStatus(StatusCode.SC_SERVICE_UNAVAILABLE);
                }
                countDownLatch.countDown();
            }, e -> {
                response.setStatus(HttpResponse.SC_INTERNAL_SERVER_ERROR);
                countDownLatch.countDown();
            });
            mDisposable.add(sub);
        } else {
            Logger.d("upload complete, print skip.");
            countDownLatch.countDown();
        }

        try {
            countDownLatch.await();
        } catch (InterruptedException e) {
            response.setBody(new StringBody("Interrupted."));
            response.setStatus(HttpResponse.SC_INTERNAL_SERVER_ERROR);
        }
    }

    private void gotoPrintSilently() {
        ARouter.getInstance().build(RoutePath.PRINT_ACTIVITY).withFlags(Intent.FLAG_ACTIVITY_NEW_TASK).navigation(BaseApplication.getInstance().getViewSub().getContext());
    }

    @GetMapping(URI_CHECK_VERSION)
    void checkVersion(HttpResponse response) {
        JSONObject versionResponse = new JSONObject();
        try {
            versionResponse.put("api", "0.1");
            versionResponse.put("server", "1.10.2");
            versionResponse.put("text", "OctoPrint 1.10.2");
            versionResponse.put("machineConnection", true);
            final ResponseBody body = new JsonBody(versionResponse);
            response.setBody(body);
            response.setStatus(StatusCode.SC_OK);
        } catch (JSONException e) {
            LogHelper.log(e);
        }
    }

    @GetMapping(value = URI_ROOT, produces = "text/html; charset=utf-8")
    void getRoot(HttpResponse response) {
        String machineName = getModel().getPreferences().getMachineName();
        String title = machineName != null ? machineName : "Snapmaker 2.0";
        int machineModel = getModel().getMachineController().getMachineModel();
        String modelName = machineModel == Constants.MACHINE_MODEL_SNAPMAKER_A150 ? "A150"
                : (machineModel == Constants.MACHINE_MODEL_SNAPMAKER_A250 ? "A250"
                : (machineModel == Constants.MACHINE_MODEL_SNAPMAKER_A350 ? "A350" : "SM2.0"));
        String ip = getIPAddress();
        String macAddr = getMacAddr();
        String firmware = getCurrentVersion();
        MachineController.WorkType workType = getModel().getMachineController().getWorkType();
        int workTypeInt = workType == MachineController.WorkType.FDM ? 1 :
                          (workType == MachineController.WorkType.LASER ? 2 :
                          (workType == MachineController.WorkType.CNC ? 3 : 0));

        long buildTime = 0L;
        try {
            buildTime = BaseApplication.getInstance()
                    .getPackageManager()
                    .getPackageInfo(BaseApplication.getInstance().getPackageName(), 0)
                    .lastUpdateTime;
        } catch (Exception ignored) {}

        String html = loadAssetText("dashboard.html")
                .replace("{{TITLE}}", title)
                .replace("{{MODEL}}", modelName)
                .replace("{{WORKTYPE}}", String.valueOf(workTypeInt))
                .replace("{{IP}}", ip != null ? ip : "")
                .replace("{{MAC}}", macAddr != null ? macAddr : "")
                .replace("{{FIRMWARE}}", firmware != null ? firmware : "")
                .replace("{{BUILD_TIME}}", String.valueOf(buildTime));

        response.setHeader("Content-Type", "text/html; charset=utf-8");
        response.setHeader("Cache-Control", "no-cache");
        response.setStatus(StatusCode.SC_OK);
        response.setBody(new StringBody(html));
    }

    @GetMapping(value = "/dashboard.css")
    void getCss(HttpResponse response) {
        response.setHeader("Content-Type", "text/css; charset=utf-8");
        response.setHeader("Cache-Control", "public, max-age=31536000, immutable");
        response.setStatus(StatusCode.SC_OK);
        response.setBody(new StringBody(loadAssetText("dashboard.css")));
    }

    @GetMapping(value = "/dashboard.js")
    void getJs(HttpResponse response) {
        response.setHeader("Content-Type", "application/javascript; charset=utf-8");
        response.setHeader("Cache-Control", "public, max-age=31536000, immutable");
        response.setStatus(StatusCode.SC_OK);
        response.setBody(new StringBody(loadAssetText("dashboard.js")));
    }

    private String loadAssetText(String fileName) {
        try (java.io.InputStream is = BaseApplication.getInstance().getAssets().open(fileName);
             java.io.BufferedReader reader = new java.io.BufferedReader(
                     new java.io.InputStreamReader(is, java.nio.charset.StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line).append('\n');
            }
            return sb.toString();
        } catch (Exception e) {
            LogHelper.log(e);
            return "<html><body><h1>Dashboard asset missing</h1></body></html>";
        }
    }

    public Observable<Boolean> preparePrint(File file) {

        int fileType = Constants.FILE_TYPE_3DP;

        MachineController.WorkType workType = getModel().getMachineController().getWorkType();
        boolean isFileTypeConflict = false;
        switch (workType) {
            case FDM:
                isFileTypeConflict = fileType != Constants.FILE_TYPE_3DP;
                break;
            case LASER:
                isFileTypeConflict = fileType != Constants.FILE_TYPE_LASER;
                break;
            case CNC:
                isFileTypeConflict = fileType != Constants.FILE_TYPE_CNC;
                break;
            default:
                isFileTypeConflict = true;
                break;

        }
        if (isFileTypeConflict) {
            Logger.w("prepare print failed, file type conflict");
            return Observable.just(false);
        }

        final CountDownLatch countDownLatch = new CountDownLatch(1);
        IFile iFile = new FabLocalFile(file);
        getModel().getRemoteController().setFile(iFile);
        getModel().getRemoteController().setFileType(fileType);
        getModel().getRemoteController().setFileName(file.getName());
        // Workspace
        getModel().getWorkspace().setPrintSource(Constants.PRINT_SOURCE_LUBAN);
        getModel().getWorkspace().setRemotePrintToWorkSpace(file);

        final IGcodeParser parser = new GcodeParser();
        parser.startParse(iFile, fileType);

        // Wait file parsing to finish
        Disposable sub = parser.getParseProgressObservable()
                .throttleLast(100, TimeUnit.MILLISECONDS)
                .distinctUntilChanged()
                .subscribe(progress -> {
                    Logger.d("progress = " + progress);
                    if (progress == 100) {
                        getModel().getRemoteController().reset();
                        getModel().getRemoteController().setTotalLines(parser.getTotalLinesCount());
                        getModel().getRemoteController().setEstimatedTime(parser.getEstimatedTime());

                        getModel().getWorkspace().setEstimatedTime(parser.getEstimatedTime());
                        getModel().getWorkspace().setFileTotalLineCount(parser.getTotalLinesCount());
                        countDownLatch.countDown();
                    }
                }, e -> {
                    Logger.w("Prepare print failed, parse file error.");
                    countDownLatch.countDown();
                });
        mDisposable.add(sub);

        try {
            countDownLatch.await();
            return Observable.just(true);
        } catch (InterruptedException e) {
            return Observable.just(false);
        }
    }

    public Observable<Boolean> startPrint() {
        SingleSubject<Boolean> singleSubject = SingleSubject.create();

        Disposable sub = getModel().getRemoteController().start()
                .subscribe(retCode -> {
                    if (retCode == 0) {
                        singleSubject.onSuccess(true);
                    } else {
                        singleSubject.onSuccess(false);
                    }
                }, e -> {
                    LogHelper.log(e);
                    singleSubject.onSuccess(false);
                });
        mDisposable.add(sub);

        return singleSubject.toObservable();
    }


    private String getIPAddress() {
        // check ip address
        String addressString = "Not Connected";
        try {
            List<NetworkInterface> interfaceList = Collections.list(NetworkInterface.getNetworkInterfaces());
            for (NetworkInterface networkInterface : interfaceList) {
                List<InetAddress> addresses = Collections.list(networkInterface.getInetAddresses());
                for (InetAddress address : addresses) {
                    if (!address.isLoopbackAddress()) {
                        String sAddr = address.getHostAddress();
                        boolean isIPv4 = sAddr.indexOf(':') < 0;

                        if (isIPv4) {
                            addressString = sAddr;
                        }
                    }
                }
            }
        } catch (SocketException e) {
            LogHelper.log(e);
        }
        return addressString;
    }

    private String getMacAddr() {
        return getModel().getNetworkController().getMacAddress();
    }

    public String getCurrentVersion() {
        String lastUpdateVersion = getModel().getPreferences().getLastUpdatePackageVersion();
        String curVersion;
        if (TextUtils.isEmpty(lastUpdateVersion)) {
            curVersion = lastUpdateVersion;
        } else {
            curVersion = lastUpdateVersion;
            String[] versionSplits = lastUpdateVersion.split("_");
            if (versionSplits.length > 1) {
                curVersion = versionSplits[1];
            }
        }
        return curVersion;
    }

    public boolean isMachineStatePrinting() {
        int machinePrintStatus = getModel().getMachineController().getMachineStatus().printerStatus;
        final boolean isMachineStatusPrinting = machinePrintStatus == 3 || machinePrintStatus == 4;
        final boolean isPrintJobStatePrinting = MachinePrintJobState.isStatePrinting(getModel().getPrintController().getPrintJobState().getValue());
        return isMachineStatusPrinting && isPrintJobStatePrinting;
    }
}
