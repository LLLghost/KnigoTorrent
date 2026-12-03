package ru.knigotor;

import android.app.Application;

public final class BooktorApplication extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        UiLanguage.initialize(this);
    }
}
