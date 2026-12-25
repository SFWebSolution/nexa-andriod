package com.nexa.messenger;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import androidx.annotation.NonNull;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;

import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Native FCM receiver.
 *
 * Messages are data-only (the backend sends no `notification` block), so this
 * runs for every message. When the app is in the FOREGROUND we skip — the web
 * app's own firebase-messaging SW + messaging.onMessage renders the toast /
 * system notification, and we must not double up. When the app is backgrounded
 * or killed, this builds the system notification so the user still gets alerted.
 */
public class NexaMessagingService extends FirebaseMessagingService {

    static final String DEFAULT_CHANNEL_ID = "nexa_default";
    static final String CALL_CHANNEL_ID = "nexa_calls";
    private static final String PREFS = "nexa_prefs";
    private static final String KEY_UID = "uid";
    /* Launcher-icon badge state. The count is a running total of unread message
       notifications (calls never count) and is mirrored onto the icon through
       NotificationCompat.Builder#setNumber; the tag#id pairs let us cancel
       exactly those notifications when the user opens the app. */
    private static final String KEY_UNREAD = "unread_count";
    private static final String KEY_TAGS = "notif_tags";
    private static final String KEY_FCM_TOKEN = "fcm_token";
    private static final String BACKEND_URL = "https://nexa-backend-e6pq.onrender.com";

    @Override
    public void onNewToken(@NonNull String token) {
        super.onNewToken(token);
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_FCM_TOKEN, token).apply();
        android.util.Log.i("NexaFCM", "onNewToken");
        String uid = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_UID, null);
        if (uid != null && !uid.isEmpty()) {
            postToken(uid, token);
        }
    }

    @Override
    public void onMessageReceived(@NonNull RemoteMessage message) {
        super.onMessageReceived(message);

        Map<String, String> data = message.getData();
        String title = data.get("title");
        String body = data.get("body");
        if (title == null || title.isEmpty()) title = "Nexa Messenger";
        if (body == null || body.isEmpty()) body = "You have a new message";

        boolean isCall = "true".equals(data.get("isCall"));

        // Calls ALWAYS notify, even in the foreground. This message carries an
        // android.notification block, so onMessageReceived only runs while the
        // app is foregrounded and the WebView can never show it (Android WebView
        // has no Web Push). Skipping here would mean calls never notify at all.
        // Messages still skip in the foreground: the web app shows those itself.
        if (MainActivity.isForeground && !isCall) return;
        String msgId = data.get("messageId");
        String chatUid = data.get("chatUid");
        if (chatUid == null || chatUid.isEmpty()) chatUid = data.get("senderUid");

        ensureChannels(this);

        try {
            NotificationCompat.Builder builder = new NotificationCompat.Builder(
                    this, isCall ? CALL_CHANNEL_ID : DEFAULT_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
                    .setColor(getResources().getColor(R.color.notif_accent))
                    .setAutoCancel(true)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(isCall ? NotificationCompat.CATEGORY_CALL : NotificationCompat.CATEGORY_MESSAGE);

            if (isCall) builder.setOngoing(true);

            Intent open = new Intent(this, MainActivity.class);
            open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            if (chatUid != null && !chatUid.isEmpty()) open.putExtra("chatUid", chatUid);
            int reqCode = (msgId != null ? msgId.hashCode() : (int) (System.currentTimeMillis() & 0xffff));
            PendingIntent pi = PendingIntent.getActivity(
                    this, reqCode, open,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            builder.setContentIntent(pi);

            // Use the (tag, id, notification) overload so a message delivered to
            // several of the user's tokens collapses into ONE notification
            // (same stable tag the web SW uses).
            String tag = (!isCall && msgId != null && !msgId.isEmpty()) ? ("nexa-msg-" + msgId) : null;
            int notifId = isCall ? 2002 : (msgId != null ? msgId.hashCode() : 1001);

            // Home-screen icon badge. setNumber() is the count the launcher
            // draws. Badging itself is opted into on the CHANNEL (see
            // ensureChannels) - NotificationCompat.Builder has no setShowBadge.
            // Calls are excluded: a ringing call is not an unread message.
            if (!isCall) {
                int unread = bumpUnread(this, tag, notifId);
                builder.setNumber(unread);
                // Vivo/OriginOS ignores setNumber and needs its own provider
                // call; harmless everywhere else.
                applyLauncherBadge(this, unread);
            }

            NotificationManagerCompat.from(this).notify(tag, notifId, builder.build());
        } catch (SecurityException se) {
            // POST_NOTIFICATIONS not granted.
            android.util.Log.w("NexaFCM", "notify blocked: " + se.getMessage());
        } catch (Throwable t) {
            android.util.Log.w("NexaFCM", "notify failed: " + t.getMessage());
        }
    }

    /**
     * Count one unread message notification and remember it so it can be
     * cancelled later. Returns the new running total for setNumber().
     */
    static int bumpUnread(Context ctx, String tag, int id) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        int n = sp.getInt(KEY_UNREAD, 0);
        String entries = sp.getString(KEY_TAGS, "");
        String entry = (tag == null ? "" : tag) + "#" + id;
        // Count only NEW notifications. One message fanned out to several of the
        // user's FCM tokens arrives once per token under the SAME stable tag, so
        // incrementing unconditionally would inflate the badge (3 deliveries of
        // one message would read "3 unread").
        if (!("," + entries + ",").contains("," + entry + ",")) {
            n++;
            entries = entries.isEmpty() ? entry : entries + "," + entry;
            sp.edit().putInt(KEY_UNREAD, n).putString(KEY_TAGS, entries).apply();
        }
        return n;
    }

    /**
     * Cancel the message notifications we posted and zero the icon badge.
     * Called when the app comes to the foreground - the user has seen the
     * messages, so the home-screen count must not keep nagging.
     */
    /**
     * Vivo/OriginOS launcher badge.
     *
     * Vivo's launcher does NOT read Notification.setNumber() the way AOSP
     * launchers do, so the standard badge path produces nothing on Vivo even
     * when the channel allows badging. Vivo instead exposes a private content
     * provider that the launcher polls; pushing the count there is what actually
     * draws the number. Everything is best-effort and swallowed: on any other
     * launcher the provider simply does not exist.
     */
    static void applyLauncherBadge(Context ctx, int count) {
        try {
            android.os.Bundle extras = new android.os.Bundle();
            extras.putInt("badge", count);
            extras.putInt("app_badge", count);
            extras.putString("package", ctx.getPackageName());
            extras.putString("class", MainActivity.class.getName());
            ctx.getContentResolver().call(
                    android.net.Uri.parse("content://com.vivo.notification.request.content.provider"),
                    "setAppBadge", null, extras);
            android.util.Log.i("NexaFCM", "vivo badge -> " + count);
        } catch (Throwable t) {
            // Not a Vivo device, or the provider rejected the call.
            android.util.Log.i("NexaFCM", "vivo badge skipped: " + t.getMessage());
        }
    }

    static void clearBadge(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String entries = sp.getString(KEY_TAGS, "");
        NotificationManagerCompat nm = NotificationManagerCompat.from(ctx);
        if (!entries.isEmpty()) {
            for (String e : entries.split(",")) {
                int h = e.lastIndexOf('#');
                if (h < 0) continue;
                String tag = e.substring(0, h);
                try {
                    int id = Integer.parseInt(e.substring(h + 1));
                    if (tag.isEmpty()) nm.cancel(id);
                    else nm.cancel(tag, id);
                } catch (Throwable ignored) {
                    // Notification already gone / unparsable - nothing to undo.
                }
            }
        }
        sp.edit().putInt(KEY_UNREAD, 0).putString(KEY_TAGS, "").apply();
        applyLauncherBadge(ctx, 0);
    }

    /** Create the notification channels up-front so the OS doesn't file messages under "Miscellaneous". */
    static void ensureChannels(Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (nm == null) return;
        // Create the channel if missing, and REPAIR it if an older build created
        // it without badging. NotificationChannel is immutable once created:
        // re-creating an existing id only applies the settings the user has not
        // changed, so setShowBadge(true) must be re-applied on every call or an
        // upgraded install keeps a badge-disabled channel forever.
        NotificationChannel msg = nm.getNotificationChannel(DEFAULT_CHANNEL_ID);
        if (msg == null) {
            msg = new NotificationChannel(
                    DEFAULT_CHANNEL_ID, "Messages", NotificationManager.IMPORTANCE_HIGH);
        }
        if (!msg.canShowBadge()) {
            msg.setShowBadge(true);
            nm.createNotificationChannel(msg);
        }
        if (nm.getNotificationChannel(CALL_CHANNEL_ID) == null) {
            NotificationChannel call = new NotificationChannel(
                    CALL_CHANNEL_ID, "Calls", NotificationManager.IMPORTANCE_HIGH);
            call.setDescription("Incoming voice & video calls");
            // A ringing call should bypass silent mode / Do Not Disturb.
            call.setBypassDnd(true);
            nm.createNotificationChannel(call);
        }
    }

    private void postToken(final String uid, final String token) {
        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(BACKEND_URL + "/api/save-token");
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(15000);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                JSONObject body = new JSONObject();
                body.put("uid", uid);
                body.put("token", token);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body.toString().getBytes(StandardCharsets.UTF_8));
                }
                android.util.Log.i("NexaFCM", "save-token (onNewToken) HTTP " + conn.getResponseCode());
            } catch (Throwable t) {
                android.util.Log.w("NexaFCM", "save-token (onNewToken) failed: " + t.getMessage());
            } finally {
                if (conn != null) conn.disconnect();
            }
        }).start();
    }
}
