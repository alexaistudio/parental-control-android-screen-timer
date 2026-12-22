package dev.tvtimer.app;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;

abstract class LocalizedActivity extends Activity {
    private final SharedPreferences.OnSharedPreferenceChangeListener pinListener =
            (preferences, key) -> {
                if (ConfigStore.isRemotePinChange(key)) finish();
            };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        new ConfigStore(this).registerListener(pinListener);
    }

    @Override
    protected void onDestroy() {
        new ConfigStore(this).unregisterListener(pinListener);
        super.onDestroy();
    }

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(AppLanguage.wrap(newBase));
    }
}
