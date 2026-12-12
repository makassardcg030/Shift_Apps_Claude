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
 * NOTIFIKASI OTOMATIS 1 JAM SEBELUM SHIFT (tanpa menekan tombol alarm).
 *
 * Untuk setiap NAMA yang dipilih di widget personal, dijadwalkan SATU alarm pada
 * (jam mulai shift kerja berikutnya - 1 jam). Saat alarm berbunyi, ShiftNotifyReceiver memanggil
 * post() lalu scheduleAll() lagi untuk shift sesudahnya. Hari OFF/CUTI dilewati otomatis.
 *
 * Dijadwalkan ulang oleh: simpan jadwal baru, ganti nama widget, hapus widget, reboot,
 * perubahan jam/zona waktu, dan update aplikasi (lihat ShiftWidgetProvider.onReceive).
 *
 * Izin: POST_NOTIFICATIONS (Android 13+, diminta lewat requestPermission) dan
 * SCHEDULE_EXACT_ALARM (Android 12+, harus diaktifkan pengguna di "Alarm & pengingat").
 * Tanpa izin alarm tepat, dipakai setAndAllowWhileIdle: tetap berjalan tapi bisa meleset beberapa menit.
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
    private static final String CHANNEL_ID = "shift_h1";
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
                PersonalWidgetProvider.Entry best = null;
                for (PersonalWidgetProvider.Entry e : all) {
                    if (e.offLabel != null || !e.name.equalsIgnoreCase(name)) {
                        continue;
                    }
                    if (e.start - LEAD_MS <= now) {
                        continue;   // jam pengingatnya sudah lewat: pakai shift sesudahnya
                    }
                    if (best == null || e.start < best.start) {
                        best = e;
                    }
                }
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

    private static void setAlarm(Context context, AlarmManager am, PendingIntent pi, long atMs) {
        try {
            if (canScheduleExact(context)) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi);
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi);
            }
        } catch (SecurityException se) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi);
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
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "Pengingat shift", NotificationManager.IMPORTANCE_HIGH);
            ch.setDescription("Pengingat 1 jam sebelum shift dimulai");
            nm.createNotificationChannel(ch);
        }

        String hhmm = new SimpleDateFormat("HH:mm", Locale.US).format(new Date(startMs));
        String text = "Mulai " + hhmm + (label != null && label.length() > 0 ? " (" + label + ")" : "")
                + " \u2022 1 jam lagi";

        Intent launch = context.getPackageManager().getLaunchIntentForPackage(context.getPackageName());
        PendingIntent open = null;
        if (launch != null) {
            open = PendingIntent.getActivity(
                    context, 77, launch, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        }

        int icon = context.getResources().getIdentifier("ic_alarm", "drawable", context.getPackageName());
        if (icon == 0) {
            icon = android.R.drawable.ic_lock_idle_alarm;
        }

        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(context, CHANNEL_ID)
                : new Notification.Builder(context);
        b.setSmallIcon(icon)
                .setContentTitle("Shift " + name + " segera dimulai")
                .setContentText(text)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_REMINDER)
                .setWhen(startMs)
                .setShowWhen(true);
        if (Build.VERSION.SDK_INT < 26) {
            b.setPriority(Notification.PRIORITY_HIGH);
        }
        if (open != null) {
            b.setContentIntent(open);
        }
        try {
            nm.notify((name.hashCode() & 0x7fffffff) % 100000 + 1000, b.build());
        } catch (Exception ignored) {
            // izin notifikasi ditolak: abaikan
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
