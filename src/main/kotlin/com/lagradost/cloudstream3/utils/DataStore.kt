package com.lagradost.cloudstream3.utils

import android.content.Context
import android.content.SharedPreferences
import com.cloudstreampc.dex.DexPrefs

object DataStore {
    fun getSharedPrefs(context: Context): SharedPreferences = DexPrefs.get("data_store")
}
