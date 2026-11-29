package app.volna;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Log;

public final class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        SharedPreferences prefs = Prefs.get(context);
        if (!prefs.getBoolean("boot", false) || !prefs.getBoolean("wanted", false)) return;

        try {
            context.startForegroundService(new Intent(context, LinkService.class));
        } catch (SecurityException | IllegalStateException unavailable) {
            Log.w("VolnaBoot", "Automatic startup failed: " + unavailable.getClass().getSimpleName());
        }
    }
}
