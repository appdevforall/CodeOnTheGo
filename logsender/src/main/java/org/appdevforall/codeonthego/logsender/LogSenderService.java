/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */

package org.appdevforall.codeonthego.logsender;

import android.app.Notification;
import android.app.Notification.BigTextStyle;
import android.app.Notification.Builder;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.res.Resources;
import android.os.Build;
import android.os.Build.VERSION;
import android.os.Build.VERSION_CODES;
import android.os.IBinder;
import android.widget.Toast;
import org.appdevforall.codeonthego.logsender.utils.IdeName;
import org.appdevforall.codeonthego.logsender.utils.Logger;

/**
 * A {@link Service} which runs in the background and sends logs to AndroidIDE.
 *
 * @author Akash Yadav
 */
public class LogSenderService extends Service {

	private static final int NOTIFICATION_ID = 644;
	private static final String NOTIFICATION_CHANNEL_ID = "ide.logsender.service";
	public static final String ACTION_START_SERVICE = "ide.logsender.service.start";
	public static final String ACTION_STOP_SERVICE = "ide.logsender.service.stop";
	private final LogSender logSender = new LogSender();

	@Override
	public IBinder onBind(Intent intent) {
		Logger.debug("Unexpected request to bind.", intent);
		return null;
	}

	@Override
	public void onCreate() {
		Logger.debug("[LogSenderService] onCreate()");
		super.onCreate();
		setupNotificationChannel();
		startForeground(NOTIFICATION_ID, buildNotification());
	}

	@Override
	public void onDestroy() {
		Logger.debug("[LogSenderService] [onDestroy]");
		if (!logSender.isConnected() && !logSender.isBinding()) {
			Logger.debug("Not bound to " + IdeName.of(this) + ". Ignored.");
		} else {
			Logger.warn("Service is being destroyed. Destroying log sender...");
			logSender.destroy(getApplicationContext());
		}

		super.onDestroy();
	}

	@Override
	public int onStartCommand(Intent intent, int flags, int startId) {
		Logger.debug("onStartCommand", intent, flags, startId);

		if (intent == null || intent.getAction() == null) {
			Logger.warn("LogSenderService started with null intent: " + intent);
			stopSelf();
			return START_NOT_STICKY;
		}

		switch (intent.getAction()) {
		case ACTION_START_SERVICE:
			actionStartService();
			break;
		case ACTION_STOP_SERVICE:
			actionStopService();
			break;
		default:
			Logger.error("Unknown service action:", intent.getAction());
			break;
		}

		return START_NOT_STICKY;
	}

	@Override
	public void onTaskRemoved(Intent rootIntent) {
		Logger.debug("[LogSenderService] [onTaskRemoved]", rootIntent);

		if (!logSender.isConnected() && !logSender.isBinding()) {
			Logger.debug("Not bound to " + IdeName.of(this) + ". Ignored.");
			return;
		}

		Logger.warn("Task removed. Destroying log sender...");
		logSender.destroy(getApplicationContext());
		stopSelf();
	}

	private void actionStartService() {
		Logger.info("Starting log sender service...");

		boolean result = false;
		try {
			result = logSender.bind(getApplicationContext());
			Logger.debug("Bind to " + IdeName.of(this) + ":", result);
		} catch (Exception err) {
			Logger.error("Failed to bind to " + IdeName.of(this), err);
		}

		if (!result) {
			Toast.makeText(this, getString(R.string.msg_bind_service_failed, IdeName.of(this)), Toast.LENGTH_SHORT).show();
			actionStopService();
		}
	}

	private void actionStopService() {
		Logger.info("Stopping log sender service...");
		stopSelf();
	}

	private Notification buildNotification() {
		Resources res = getResources();

		// Set notification priority
		// If holding a wake or wifi lock consider the notification of high priority since it's using power,
		// otherwise use a low priority
		int priority = Notification.PRIORITY_LOW;

		// Build the notification
		final Builder builder = new Builder(this);
		String title = getString(R.string.notification_title);
		String text = getString(R.string.notification_text, IdeName.of(this));
		builder.setContentTitle(title);
		builder.setContentText(text);
		builder.setStyle(new BigTextStyle().bigText(text));
		builder.setPriority(priority);

		if (VERSION.SDK_INT >= VERSION_CODES.O) {
			builder.setChannelId(NOTIFICATION_CHANNEL_ID);
		}

		if (VERSION.SDK_INT >= VERSION_CODES.JELLY_BEAN_MR1) {
			builder.setShowWhen(false);
		}

		builder.setSmallIcon(R.drawable.ic_androidide_log);

		if (VERSION.SDK_INT >= VERSION_CODES.LOLLIPOP) {
			builder.setColor(0xFF607D8B);
		}

		builder.setOngoing(true);

		// Set Exit button action
		Intent exitIntent = new Intent(this, LogSenderService.class).setAction(ACTION_STOP_SERVICE);
		builder.addAction(android.R.drawable.ic_delete,
				res.getString(R.string.notification_action_exit),
				PendingIntent.getService(this, 0, exitIntent, PendingIntent.FLAG_IMMUTABLE));

		return builder.build();
	}

	private void setupNotificationChannel() {
		if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
			return;
		}

		NotificationChannel channel = new NotificationChannel(
				NOTIFICATION_CHANNEL_ID,
				getString(R.string.notification_channel_name),
				NotificationManager.IMPORTANCE_LOW);

		NotificationManager notificationManager = getSystemService(NotificationManager.class);
		if (notificationManager != null) {
			notificationManager.createNotificationChannel(channel);
		}
	}
}
