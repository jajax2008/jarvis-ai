package com.jarvis.assistant;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Brings the standby listener back after a reboot or an app update.
 *
 * <p>Android refuses microphone access to a foreground service started from the
 * background unless it holds the while-in-use permission, so failures here are
 * swallowed: the service simply keeps running without the wake listener until
 * the shell is opened, which is enough for the notification and for the next
 * command session.</p>
 */
public class BootReceiver extends BroadcastReceiver {

    private static final String TAG = "JarvisBoot";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            return;
        }
        try {
            JarvisService.send(context, JarvisService.ACTION_START);
        } catch (Throwable error) {
            Log.w(TAG, "standby service not restarted", error);
        }
    }
}
