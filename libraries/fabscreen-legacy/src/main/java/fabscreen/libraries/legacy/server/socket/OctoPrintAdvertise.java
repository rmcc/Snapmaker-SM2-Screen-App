package fabscreen.libraries.legacy.server.socket;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;

import com.orhanobut.logger.Logger;

import fabscreen.libraries.legacy.BaseApplication;

public class OctoPrintAdvertise {
    private static final String SERVICE_TYPE = "_octoprint._tcp.";
    private final NsdManager mNsdManager;
    private NsdManager.RegistrationListener mRegistrationListener;
    private boolean mIsRegistered = false;

    public OctoPrintAdvertise(Context context) {
        mNsdManager = (NsdManager) context.getApplicationContext()
                .getSystemService(Context.NSD_SERVICE);
    }

    public void start(int octoPrintPort) {
        if (mIsRegistered || mNsdManager == null) return;

        String machineName = BaseApplication.getInstance()
                .getModel()
                .getPreferences()
                .getMachineName();

        if (machineName == null || machineName.isEmpty()) {
            machineName = "Snapmaker-OctoPrint";
        }

        NsdServiceInfo serviceInfo = new NsdServiceInfo();
        serviceInfo.setServiceName(machineName);
        serviceInfo.setServiceType(SERVICE_TYPE);
        serviceInfo.setPort(octoPrintPort);

        // OctoPrint DNS-SD TXT attributes
        serviceInfo.setAttribute("path", "/");
        serviceInfo.setAttribute("version", "1.10.2");
        serviceInfo.setAttribute("api", "0.1");

        mRegistrationListener = new NsdManager.RegistrationListener() {
            @Override
            public void onServiceRegistered(NsdServiceInfo info) {
                mIsRegistered = true;
                Logger.d("OctoPrint mDNS registered: " + info.getServiceName());
            }

            @Override
            public void onRegistrationFailed(NsdServiceInfo info, int errorCode) {
                mIsRegistered = false;
                Logger.e("OctoPrint mDNS registration failed with error code: " + errorCode);
            }

            @Override
            public void onServiceUnregistered(NsdServiceInfo info) {
                mIsRegistered = false;
                Logger.d("OctoPrint mDNS unregistered");
            }

            @Override
            public void onUnregistrationFailed(NsdServiceInfo info, int errorCode) {
                Logger.e("OctoPrint mDNS unregistration failed: " + errorCode);
            }
        };

        try {
            mNsdManager.registerService(
                    serviceInfo,
                    NsdManager.PROTOCOL_DNS_SD,
                    mRegistrationListener
            );
        } catch (Exception e) {
            Logger.e("Failed to start OctoPrint mDNS: " + e.getMessage());
        }
    }

    public void stop() {
        if (mIsRegistered && mNsdManager != null && mRegistrationListener != null) {
            try {
                mNsdManager.unregisterService(mRegistrationListener);
            } catch (IllegalArgumentException e) {
                Logger.e("mDNS listener already unregistered");
            } finally {
                mIsRegistered = false;
                mRegistrationListener = null;
            }
        }
    }
}
