package me.rapierxbox.shellyelevatev2;

import static android.content.Context.MODE_PRIVATE;
import static me.rapierxbox.shellyelevatev2.Constants.SHARED_PREFERENCES_NAME;
import static me.rapierxbox.shellyelevatev2.Constants.SP_LITE_MODE;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.util.Log;

import java.util.Objects;

import me.rapierxbox.shellyelevatev2.helper.ServiceHelper;


public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        Log.i("BootReceiver", "Received intent: " + intent.getAction());

        if (Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
            Log.i("BootReceiver", "Starting... (If not already started)");

            ServiceHelper.ensureKioskService(context);

            SharedPreferences prefs = context.getSharedPreferences(SHARED_PREFERENCES_NAME, Context.MODE_PRIVATE);
            boolean liteMode = prefs.getBoolean(SP_LITE_MODE, false);

            if (liteMode) {
                Log.i("BootReceiver", "Lite mode enabled, skipping MainActivity");
            } else {
                // android 10+ drops activity starts from the background unless the
                // app can draw over other apps; the kiosk watchdog retries anyway
                if (!android.provider.Settings.canDrawOverlays(context)) {
                    Log.w("BootReceiver", "draw-over-apps not granted; the boot-time activity " +
                            "start may be dropped when another app owns the screen. " +
                            "Run tools/setup-watchdog.sh to grant it.");
                }
                Log.i("BootReceiver", "Starting MainActivity");
                Intent activityIntent = new Intent(context, MainActivity.class);
                activityIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(activityIntent);
            }
        }
    }
}
