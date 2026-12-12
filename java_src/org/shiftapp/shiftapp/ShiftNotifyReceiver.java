package org.shiftapp.shiftapp;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Menerima alarm "1 jam sebelum shift" dari ShiftNotifier, menampilkan notifikasi, lalu menjadwalkan yang berikutnya. */
public class ShiftNotifyReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ShiftNotifier.ACTION_NOTIFY.equals(intent.getAction())) {
            return;
        }
        ShiftNotifier.post(
                context,
                intent.getStringExtra(ShiftNotifier.EXTRA_NAME),
                intent.getLongExtra(ShiftNotifier.EXTRA_START, 0L),
                intent.getStringExtra(ShiftNotifier.EXTRA_LABEL));
        ShiftNotifier.scheduleAll(context);
    }
}
