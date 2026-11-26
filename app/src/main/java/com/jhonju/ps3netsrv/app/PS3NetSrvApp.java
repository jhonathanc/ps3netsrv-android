package com.jhonju.ps3netsrv.app;

import android.content.Context;

import androidx.multidex.MultiDexApplication;

import com.jhonju.ps3netsrv.app.utils.LocaleHelper;

public class PS3NetSrvApp extends MultiDexApplication {

    private static Context appContext;

    @Override
    public void onCreate() {
        super.onCreate();
        appContext = LocaleHelper.followLanguage(getApplicationContext());
    }

    public static Context getAppContext() {
        return appContext;
    }
}
