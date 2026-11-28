package com.testlogger.app

import android.content.Context

object Prefs {
    private fun sp(c: Context) = c.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)
    fun alertOn(c: Context) = sp(c).getBoolean("alertOn", true)
    fun alertLimit(c: Context) = sp(c).getFloat("alertLimit", 45f)
    fun setAlertOn(c: Context, v: Boolean) = sp(c).edit().putBoolean("alertOn", v).apply()
    fun setAlertLimit(c: Context, v: Float) = sp(c).edit().putFloat("alertLimit", v).apply()
    fun darkTheme(c: Context) = sp(c).getBoolean("darkTheme", false)
    fun setDarkTheme(c: Context, v: Boolean) = sp(c).edit().putBoolean("darkTheme", v).apply()
    fun batteryBeepOn(c: Context) = sp(c).getBoolean("batteryBeepOn", false)
    fun setBatteryBeepOn(c: Context, v: Boolean) = sp(c).edit().putBoolean("batteryBeepOn", v).apply()
    fun batteryStrictWakeLock(c: Context) = sp(c).getBoolean("batteryStrictWakeLock", true)
    fun setBatteryStrictWakeLock(c: Context, v: Boolean) = sp(c).edit().putBoolean("batteryStrictWakeLock", v).apply()
}
