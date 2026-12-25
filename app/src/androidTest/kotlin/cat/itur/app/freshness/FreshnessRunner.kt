/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.freshness

import android.app.Application
import android.content.Context
import androidx.test.runner.AndroidJUnitRunner
import cat.itur.app.BuildConfig
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions

/**
 * Gives the `local` flavour an API key of the expected shape.
 *
 * The callable client refuses that flavour's placeholder key before it sends anything, so neither
 * the driver nor the application could join or leave an activity. The Firebase emulators accept any
 * key. This has to happen before Firebase initialises itself from the application's resources.
 */
class FreshnessRunner : AndroidJUnitRunner() {
    override fun newApplication(loader: ClassLoader?, className: String?, context: Context?): Application {
        val application = super.newApplication(loader, className, context)
        if (BuildConfig.FLAVOR == "local") {
            val bundled = requireNotNull(FirebaseOptions.fromResource(application))
            val options = FirebaseOptions.Builder(bundled).setApiKey("AIza" + "0".repeat(KEY_SUFFIX_LENGTH)).build()
            FirebaseApp.initializeApp(application, options)
        }
        return application
    }

    private companion object {
        const val KEY_SUFFIX_LENGTH = 35
    }
}
