package com.bilko.fs2vr;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.util.Log;

/**
 * App icon entry point (no UI): opens the mod launcher panel (ModsActivity), which starts the
 * game. Extras (e.g. fsoArgs for testing) are passed on.
 */
public class LaunchActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Log.i("FS2VR", "opening the mod launcher");
        Intent next = new Intent(this, ModsActivity.class);
        Intent src = getIntent();
        if (src != null && src.getExtras() != null) next.putExtras(src.getExtras());
        next.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(next);
        finish();
        overridePendingTransition(0, 0);
    }
}
