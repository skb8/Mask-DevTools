package cat.narezany.margyt.plugin;

import android.app.Activity;

// Compile-only declarations for the MargyT API 3 hooks used by this plugin.
public abstract class MargyPlugin {
    public boolean onOpenSettings(Activity activity) {
        return false;
    }

    public void onStop() {}
}
