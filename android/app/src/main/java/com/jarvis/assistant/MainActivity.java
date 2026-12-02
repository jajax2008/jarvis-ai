package com.jarvis.assistant;

import android.Manifest;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.webkit.PermissionRequest;

import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.getcapacitor.BridgeActivity;
import com.getcapacitor.BridgeWebChromeClient;

import java.util.ArrayList;
import java.util.List;

/**
 * J.A.R.V.I.S. shell.
 *
 * Android WebView refuses getUserMedia and SpeechRecognition unless the host
 * app both holds the runtime permission and grants the page's PermissionRequest.
 * Nothing prompts on its own here, so the microphone and camera are requested on
 * launch and every capture request from the WebView is granted outright.
 */
public class MainActivity extends BridgeActivity {

    private static final int JARVIS_PERMISSIONS = 4711;

    private static final String[] RUNTIME_PERMISSIONS = {
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.CAMERA
    };

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        requestJarvisPermissions();

        getBridge().getWebView().setWebChromeClient(new BridgeWebChromeClient(getBridge()) {
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (!isGranted(Manifest.permission.RECORD_AUDIO) || !isGranted(Manifest.permission.CAMERA)) {
                            requestJarvisPermissions();
                        }
                        // audio capture (mic) and video capture (torch) go straight through
                        request.grant(request.getResources());
                    }
                });
            }
        });
    }

    private boolean isGranted(String permission) {
        return ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestJarvisPermissions() {
        List<String> missing = new ArrayList<>();
        for (String permission : RUNTIME_PERMISSIONS) {
            if (!isGranted(permission)) {
                missing.add(permission);
            }
        }
        if (!missing.isEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toArray(new String[0]), JARVIS_PERMISSIONS);
        }
    }
}
