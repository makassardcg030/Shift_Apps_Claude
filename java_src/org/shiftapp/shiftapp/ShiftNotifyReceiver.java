package org.shiftapp.shiftapp;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Menerima alarm "1 jam sebelum shift" dari ShiftNotifier: membunyikan alarm lalu menjadwalkan yang berikutnya.
 * Juga menangani tombol "Matikan" pada notifikasi alarm.
 */
public class ShiftNotifyReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) {
            return;
        }
        String action = intent.getAction();
        if (ShiftNotifier.ACTION_STOP.equals(action)) {
            ShiftNotifier.stopRinging(context, intent.getIntExtra(ShiftNotifier.EXTRA_NOTIF_ID, 0));
            return;
        }
        if (!ShiftNotifier.ACTION_NOTIFY.equals(action)) {
            return;
        }
        ShiftNotifier.post(
                context,
                intent.getStringExtra(ShiftNotifier.EXTRA_NAME),
                intent.getLongExtra(ShiftNotifier.EXTRA_START, 0L),
                intent.getStringExtra(ShiftNotifier.EXTRA_LABEL));
        ShiftNotifier.scheduleAll(context);
        PersonalWidgetProvider.updateAll(context);   // teks "Alarm ..." di widget ikut maju ke shift berikutnya
    }
}
