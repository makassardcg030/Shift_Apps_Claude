package org.shiftapp.shiftapp;

import android.app.Activity;
import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * ALARM OTOMATIS 1 JAM SEBELUM SHIFT (tanpa menekan tombol alarm).
 *
 * Untuk setiap NAMA yang dipilih di widget personal, dijadwalkan SATU alarm pada
 * (jam mulai shift kerja berikutnya - 1 jam) lewat AlarmManager.setAlarmClock(): tepat waktu,
 * tembus Doze, tidak butuh izin "Alarm & pengingat", dan tampil sebagai "alarm berikutnya"
 * di sistem. Saat waktunya tiba, ShiftNotifyReceiver memanggil post() yang membunyikan alarm
 * (suara alarm berulang + getar + layar menyala) sampai dimatikan, lalu scheduleAll() lagi
 * untuk shift sesudahnya. Hari OFF/CUTI dilewati otomatis.
 *
 * Dijadwalkan ulang oleh: simpan jadwal baru, ganti nama widget, hapus widget, reboot,
 * perubahan jam/zona waktu, dan update aplikasi (lihat ShiftWidgetProvider.onReceive).
 *
 * Izin: POST_NOTIFICATIONS (Android 13+, diminta lewat requestPermission) karena alarm
 * dibunyikan lewat notifikasi berkanal ALARM. Izin alarm tepat tidak diperlukan.
 */
public class ShiftNotifier {

    static final String ACTION_NOTIFY = "org.shiftapp.shiftapp.SHIFT_NOTIFY";
    static final String EXTRA_NAME = "notify_name";
    static final String EXTRA_START = "notify_start_ms";
    static final String EXTRA_LABEL = "notify_label";

    private static final String PREFS = "shift_widget";
    private static final String KEY_SCHEDULE = "schedule";
    private static final String KEY_ENABLED = "notify_enabled";
    private static final String KEY_SCHEDULED = "notify_scheduled_names";
    private static final String OLD_CHANNEL_ID = "shift_h1";   // kanal lama (hanya notifikasi biasa)
    private static final String CHANNEL_ID = "shift_alarm";
    static final String ACTION_STOP = "org.shiftapp.shiftapp.SHIFT_NOTIFY_STOP";
    static final String EXTRA_NOTIF_ID = "notify_id";
    private static final long RING_TIMEOUT_MS = 2L * 60L * 1000L;   // berhenti sendiri setelah 2 menit
    private static final long HOUR_MS = 60L * 60L * 1000L;
    private static final long LEAD_MS = HOUR_MS;
    private static final int PERM_REQUEST = 4712;

    // ------------------------------------------------------------ pengaturan
    public static boolean isEnabled(Context context) {
        return prefs(context).getBoolean(KEY_ENABLED, true);
    }

    public static void setEnabled(Context context, boolean on) {
        prefs(context).edit().putBoolean(KEY_ENABLED, on).apply();
        scheduleAll(context);
    }

    /** Diminta dari Python saat aplikasi dibuka (hanya muncul sekali selama belum dijawab). */
    public static void requestPermission(Activity activity) {
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                String p = "android.permission.POST_NOTIFICATIONS";
                if (activity.checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) {
                    activity.requestPermissions(new String[]{p}, PERM_REQUEST);
                }
            } catch (Exception ignored) {
            }
        }
    }

    /** true bila alarm tepat waktu diizinkan (Android < 12 selalu true). */
    public static boolean canScheduleExact(Context context) {
        if (Build.VERSION.SDK_INT < 31) {
            return true;
        }
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        return am != null && am.canScheduleExactAlarms();
    }

    /** Membuka layar pengaturan "Alarm & pengingat" untuk aplikasi ini (Android 12+). */
    public static void openExactAlarmSettings(Activity activity) {
        if (Build.VERSION.SDK_INT < 31) {
            return;
        }
        try {
            Intent in = new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM);
            in.setData(Uri.parse("package:" + activity.getPackageName()));
            activity.startActivity(in);
        } catch (Exception ignored) {
        }
    }

    // ------------------------------------------------------------- penjadwalan
    public static void scheduleAll(Context context) {
        try {
            AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            if (am == null) {
                return;
            }
            SharedPreferences sp = prefs(context);

            // 1) batalkan alarm lama
            String old = sp.getString(KEY_SCHEDULED, "");
            for (String n : old.split("\n")) {
                if (n.length() > 0) {
                    PendingIntent pi = pendingFor(context, n, 0L, "");
                    am.cancel(pi);
                    pi.cancel();
                }
            }
            sp.edit().putString(KEY_SCHEDULED, "").apply();
            if (!isEnabled(context)) {
                return;
            }

            // 2) satu alarm per nama yang dipilih di widget personal
            long now = System.currentTimeMillis();
            List<PersonalWidgetProvider.Entry> all =
                    PersonalWidgetProvider.parse(sp.getString(KEY_SCHEDULE, ""));
            StringBuilder scheduled = new StringBuilder();
            for (String name : selectedNames(context)) {
                PersonalWidgetProvider.Entry best = nextAlarmEntry(all, name, now);
                if (best == null) {
                    continue;
                }
                String label = String.format(Locale.US, "%02d+%d", best.hour, best.dur);
                setAlarm(context, am, pendingFor(context, name, best.start, label), best.start - LEAD_MS);
                scheduled.append(name).append('\n');
            }
            sp.edit().putString(KEY_SCHEDULED, scheduled.toString()).apply();
        } catch (Exception ignored) {
            // penjadwalan gagal tidak boleh menjatuhkan widget/aplikasi
        }
    }

    /** Shift kerja terdekat milik name yang jam alarmnya (mulai - 1 jam) masih di depan; null bila tidak ada. */
    static PersonalWidgetProvider.Entry nextAlarmEntry(
            List<PersonalWidgetProvider.Entry> all, String name, long now) {
        PersonalWidgetProvider.Entry best = null;
        for (PersonalWidgetProvider.Entry e : all) {
            if (e.offLabel != null || !e.name.equalsIgnoreCase(name)) {
                continue;
            }
            if (e.start - LEAD_MS <= now) {
                continue;   // jam alarmnya sudah lewat: pakai shift sesudahnya
            }
            if (best == null || e.start < best.start) {
                best = e;
            }
        }
        return best;
    }

    /** Waktu (ms) alarm otomatis berikutnya untuk name, atau -1 bila tidak ada / dimatikan. Dipakai widget. */
    public static long nextAlarmTime(Context context, String name) {
        if (name == null || name.length() == 0 || !isEnabled(context)) {
            return -1L;
        }
        PersonalWidgetProvider.Entry e = nextAlarmEntry(
                PersonalWidgetProvider.parse(prefs(context).getString(KEY_SCHEDULE, "")),
                name, System.currentTimeMillis());
        return e == null ? -1L : e.start - LEAD_MS;
    }

    private static void setAlarm(Context context, AlarmManager am, PendingIntent pi, long atMs) {
        try {
            // setAlarmClock: dianggap alarm jam oleh sistem -> tepat waktu & tidak butuh izin alarm tepat.
            Intent show = context.getPackageManager().getLaunchIntentForPackage(context.getPackageName());
            PendingIntent showPi = show == null ? null : PendingIntent.getActivity(
                    context, 78, show, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            am.setAlarmClock(new AlarmManager.AlarmClockInfo(atMs, showPi), pi);
        } catch (Exception e) {
            try {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi);
            } catch (Exception ignored) {
            }
        }
    }

    private static PendingIntent pendingFor(Context context, String name, long startMs, String label) {
        Intent in = new Intent(context, ShiftNotifyReceiver.class);
        in.setAction(ACTION_NOTIFY);
        in.setData(Uri.parse("shiftnotify://" + Uri.encode(name)));   // pembeda tiap nama
        in.putExtra(EXTRA_NAME, name);
        in.putExtra(EXTRA_START, startMs);
        in.putExtra(EXTRA_LABEL, label);
        return PendingIntent.getBroadcast(
                context, 0, in, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static List<String> selectedNames(Context context) {
        Set<String> names = new LinkedHashSet<String>();
        AppWidgetManager manager = AppWidgetManager.getInstance(context);
        int[] ids = manager.getAppWidgetIds(new ComponentName(context, PersonalWidgetProvider.class));
        for (int id : ids) {
            String n = PersonalWidgetProvider.getSelectedName(context, id);
            if (n != null && n.length() > 0) {
                names.add(n);
            }
        }
        return new ArrayList<String>(names);
    }

    // ---------------------------------------------------------------- notifikasi
    static void post(Context context, String name, long startMs, String label) {
        if (name == null || !isEnabled(context)) {
            return;
        }
        long now = System.currentTimeMillis();
        // Penjaga: abaikan alarm yang nyasar (mis. bunyi jauh dari waktunya) atau nama yang sudah dihapus.
        if (startMs <= now - HOUR_MS || startMs - now > 2L * HOUR_MS) {
            return;
        }
        boolean stillSelected = false;
        for (String n : selectedNames(context)) {
            if (n.equalsIgnoreCase(name)) {
                stillSelected = true;
            }
        }
        if (!stillSelected) {
            return;
        }

        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) {
            return;
        }
        Uri sound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
        if (sound == null) {
            sound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
        }
        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build();
        long[] vibe = new long[]{0, 700, 500, 700, 500, 700, 500};
        if (Build.VERSION.SDK_INT >= 26) {
            nm.deleteNotificationChannel(OLD_CHANNEL_ID);
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "Alarm shift", NotificationManager.IMPORTANCE_HIGH);
            ch.setDescription("Alarm otomatis 1 jam sebelum shift dimulai");
            ch.setSound(sound, attrs);
            ch.enableVibration(true);
            ch.setVibrationPattern(vibe);
            ch.setBypassDnd(true);   // berlaku bila pengguna mengizinkan; alarm tetap lolos mode DND "hanya alarm"
            ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            nm.createNotificationChannel(ch);
        }

        String hhmm = new SimpleDateFormat("HH:mm", Locale.US).format(new Date(startMs));
        String text = "Mulai " + hhmm + (label != null && label.length() > 0 ? " (" + label + ")" : "")
                + " \u2022 1 jam lagi";
        int notifId = (name.hashCode() & 0x7fffffff) % 100000 + 1000;

        Intent launch = context.getPackageManager().getLaunchIntentForPackage(context.getPackageName());
        PendingIntent open = null;
        if (launch != null) {
            open = PendingIntent.getActivity(
                    context, 77, launch, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        }

        Intent stop = new Intent(context, ShiftNotifyReceiver.class);
        stop.setAction(ACTION_STOP);
        stop.putExtra(EXTRA_NOTIF_ID, notifId);
        PendingIntent stopPi = PendingIntent.getBroadcast(
                context, notifId, stop, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        int icon = context.getResources().getIdentifier("ic_alarm", "drawable", context.getPackageName());
        if (icon == 0) {
            icon = android.R.drawable.ic_lock_idle_alarm;
        }

        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(context, CHANNEL_ID)
                : new Notification.Builder(context);
        b.setSmallIcon(icon)
                .setContentTitle("\u23F0 Shift " + name + " segera dimulai")
                .setContentText(text)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_ALARM)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setWhen(startMs)
                .setShowWhen(true)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Matikan", stopPi);
        if (Build.VERSION.SDK_INT >= 26) {
            b.setTimeoutAfter(RING_TIMEOUT_MS);
        }
        if (Build.VERSION.SDK_INT < 26) {
            b.setPriority(Notification.PRIORITY_MAX);
            b.setSound(sound, AudioManager.STREAM_ALARM);
            b.setVibrate(vibe);
        }
        if (open != null) {
            b.setContentIntent(open);
            b.setFullScreenIntent(open, true);   // layar menyala saat terkunci (izin USE_FULL_SCREEN_INTENT)
        }
        try {
            Notification n = b.build();
            n.flags |= Notification.FLAG_INSISTENT;   // suara & getar berulang sampai dimatikan / timeout
            nm.notify(notifId, n);
        } catch (Exception ignored) {
            // izin notifikasi ditolak: abaikan
        }
    }

    /** Mematikan alarm yang sedang berbunyi (tombol "Matikan"). */
    static void stopRinging(Context context, int notifId) {
        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.cancel(notifId);
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
