package org.appdevforall.codeonthego.targetruntime;

import android.app.Application;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;

/**
 * Starts {@link TargetRuntime} before Application.onCreate, the way LogSenderInstaller starts LogSender. Never lets a failure reach the app's start-up.
 */
public final class TargetRuntimeInstaller extends ContentProvider {

	@Override
	public int delete(Uri uri, String selection, String[] selectionArgs) {
		return 0;
	}

	@Override
	public String getType(Uri uri) {
		return null;
	}

	@Override
	public Uri insert(Uri uri, ContentValues values) {
		return null;
	}

	@Override
	public boolean onCreate() {
		try {
			TargetRuntime.install((Application) getContext().getApplicationContext());
		} catch (Throwable e) {
			RuntimeLog.w("The CoGo target runtime did not start", e);
		}
		return true;
	}

	@Override
	public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
		return null;
	}

	@Override
	public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
		return 0;
	}
}
