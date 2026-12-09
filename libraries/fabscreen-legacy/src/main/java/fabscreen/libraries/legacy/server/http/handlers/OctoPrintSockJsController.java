package fabscreen.libraries.legacy.server.http.handlers;

import com.yanzhenjie.andserver.annotation.GetMapping;
import com.yanzhenjie.andserver.annotation.RestController;
import com.yanzhenjie.andserver.framework.body.JsonBody;
import com.yanzhenjie.andserver.http.HttpResponse;
import com.yanzhenjie.andserver.util.StatusCode;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.concurrent.ThreadLocalRandom;

import fabscreen.libraries.legacy.lib.LogHelper;

@RestController
public class OctoPrintSockJsController extends BaseRequestHandler {
    @GetMapping("/sockjs/info")
    void getSockJsInfo(HttpResponse response) {
        try {
            JSONObject info = new JSONObject();
            info.put("websocket", true);
            info.put("origins", new JSONArray().put("*:*"));
            info.put("cookie_needed", false);
            info.put("entropy", ThreadLocalRandom.current().nextInt(100_000_000, 999_999_999));

            response.setHeader("Content-Type", "application/json; charset=UTF-8");
            response.setHeader("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0");
            response.setStatus(StatusCode.SC_OK);
            response.setBody(new JsonBody(info));
        } catch (JSONException e) {
            LogHelper.log(e);
        }
    }
}
