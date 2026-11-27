package dev.margyt.masks;

import android.app.Activity;
import android.app.Application;
import android.app.Fragment;
import android.app.FragmentManager;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;

@SuppressWarnings("deprecation")
public final class DocumentPicker extends Fragment {
    private static final String TAG = "dev.margyt.masks.document-picker";
    private static final String SAVED_ANDROID_FRAGMENTS = "android:fragments";
    private Application app;
    private Lifecycle lifecycle;
    private Selected selected;

    interface Selected {
        void accept(Uri uri);
    }

    static void launch(Activity activity, Intent intent, Selected selected) {
        FragmentManager manager = activity.getFragmentManager();
        if (manager.isStateSaved() || !manager.getFragments().isEmpty()) {
            throw new IllegalStateException("Повторите выбор файла из настроек плагина.");
        }
        DocumentPicker picker = new DocumentPicker();
        picker.selected = selected;
        manager.beginTransaction().add(picker, TAG).commitNow();
        picker.app = activity.getApplication();
        picker.lifecycle = new Lifecycle() {
            @Override public void onActivitySaveInstanceState(Activity saved, Bundle state) {
                if (saved != activity) return;
                // The host Activity's class loader cannot restore an MTP fragment.
                // Drop the snapshot only when it contains just our transient picker.
                if (manager.getFragments().size() == 1
                        && manager.getFragments().get(0) == picker) {
                    state.remove(SAVED_ANDROID_FRAGMENTS);
                }
            }
        };
        picker.app.registerActivityLifecycleCallbacks(picker.lifecycle);
        try {
            picker.startActivityForResult(intent, 1);
        } catch (RuntimeException error) {
            picker.finish();
            throw error;
        }
    }

    static void cancel(Activity activity) {
        Fragment fragment = activity.getFragmentManager().findFragmentByTag(TAG);
        if (fragment instanceof DocumentPicker) ((DocumentPicker) fragment).finish();
    }

    @Override public void onActivityResult(int request, int result, Intent data) {
        if (request != 1) return;
        Selected callback = selected;
        finish();
        if (result != Activity.RESULT_OK || data == null || callback == null) return;
        Uri uri = data.getData();
        if (uri != null && "content".equals(uri.getScheme())) callback.accept(uri);
    }

    @Override public void onDestroy() {
        release();
        super.onDestroy();
    }

    private void finish() {
        selected = null;
        FragmentManager manager = getFragmentManager();
        if (manager != null && !manager.isDestroyed()) {
            manager.beginTransaction().remove(this).commitNowAllowingStateLoss();
        } else {
            release();
        }
    }

    private void release() {
        selected = null;
        if (lifecycle != null) {
            app.unregisterActivityLifecycleCallbacks(lifecycle);
            lifecycle = null;
            app = null;
        }
    }

    abstract static class Lifecycle implements Application.ActivityLifecycleCallbacks {
        @Override public void onActivityCreated(Activity activity, Bundle state) {}
        @Override public void onActivityStarted(Activity activity) {}
        @Override public void onActivityResumed(Activity activity) {}
        @Override public void onActivityPaused(Activity activity) {}
        @Override public void onActivityStopped(Activity activity) {}
        @Override public void onActivitySaveInstanceState(Activity activity, Bundle state) {}
        @Override public void onActivityDestroyed(Activity activity) {}
    }
}
