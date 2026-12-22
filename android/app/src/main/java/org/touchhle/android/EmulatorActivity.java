/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.touchhle.android;

import android.content.Intent;
import android.os.Process;

import org.libsdl.app.SDLActivity;

/**
 * Runs the touchHLE emulator inside its own ":emulator" process so that guest
 * exit() calls (which call std::process::exit) never kill the Material launcher.
 */
public class EmulatorActivity extends SDLActivity {
    public static final String EXTRA_ARGS = "org.touchhle.android.extra.ARGS";

    @Override
    protected String[] getLibraries() {
        return new String[]{
            "SDL2",
            "touchHLE"
        };
    }

    @Override
    protected String[] getArguments() {
        Intent intent = getIntent();
        if (intent != null) {
            String[] args = intent.getStringArrayExtra(EXTRA_ARGS);
            if (args != null) {
                return args;
            }
        }
        return new String[0];
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        // Each emulator run needs a clean Rust/SDL state. The launcher lives in a
        // different process, so killing only this ":emulator" process is safe and
        // makes launching the next app work reliably.
        Process.killProcess(Process.myPid());
    }
}
