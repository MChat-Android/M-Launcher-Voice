package com.m.launchervoice

import android.app.Application
import com.google.firebase.FirebaseApp
import com.google.firebase.appcheck.FirebaseAppCheck
import com.google.firebase.appcheck.playintegrity.PlayIntegrityAppCheckProviderFactory

/**
 * Initializes App Check before any Activity or service can use Firebase.
 *
 * Enforcement intentionally remains a Firebase Console rollout step so
 * existing users are not locked out before production metrics are reviewed.
 */
class MAsistenApplication : Application() {
    override fun onCreate() {
        super.onCreate()

        // FirebaseInitProvider normally initializes the default app first.
        // Keep startup safe on builds where Firebase configuration is absent.
        if (FirebaseApp.getApps(this).isNotEmpty()) {
            FirebaseAppCheck.getInstance().installAppCheckProviderFactory(
                PlayIntegrityAppCheckProviderFactory.getInstance()
            )
        }
    }
}
