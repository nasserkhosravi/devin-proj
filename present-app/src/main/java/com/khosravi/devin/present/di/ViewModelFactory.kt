package com.khosravi.devin.present.di

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.khosravi.devin.present.data.AppPref
import com.khosravi.devin.present.data.UserSettings
import com.khosravi.devin.present.data.CacheRepository
import com.khosravi.devin.present.data.FilterRepository
import com.khosravi.devin.present.data.FilterUsageRepository
import com.khosravi.devin.present.date.CalendarProxy
import com.khosravi.devin.present.present.ExportViewModel
import com.khosravi.devin.present.present.http.HttpDetailViewModel
import com.khosravi.devin.present.present.ReaderViewModel
import com.khosravi.devin.present.launcher.DeeplinkScanner
import com.khosravi.devin.present.launcher.HomeScreenShortcuts
import com.khosravi.devin.present.launcher.LaunchRepository
import com.khosravi.devin.present.launcher.LauncherViewModel
import java.lang.IllegalArgumentException

class ViewModelFactory(
    private val application: Application,
    private val calendar: CalendarProxy,
    private val filterRepository: FilterRepository,
    private val filterUsageRepository: FilterUsageRepository,
    private val cacheRepo: CacheRepository,
    private val userSettings: UserSettings,
    private val appPref: AppPref,
    private val launchRepository: LaunchRepository,
    private val deeplinkScanner: DeeplinkScanner,
    private val homeScreenShortcuts: HomeScreenShortcuts,
) : ViewModelProvider.Factory {

    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        return when {
            modelClass.isAssignableFrom(ReaderViewModel::class.java) -> {
                ReaderViewModel(application, calendar, filterRepository, filterUsageRepository, cacheRepo, userSettings, appPref) as T
            }

            modelClass.isAssignableFrom(HttpDetailViewModel::class.java) -> {
                HttpDetailViewModel(application, cacheRepo, calendar) as T
            }

            modelClass.isAssignableFrom(ExportViewModel::class.java) -> {
                ExportViewModel(application, cacheRepo, calendar) as T
            }

            modelClass.isAssignableFrom(LauncherViewModel::class.java) -> {
                LauncherViewModel(application, cacheRepo, launchRepository, deeplinkScanner, homeScreenShortcuts) as T
            }

            else -> throw IllegalArgumentException()
        }
    }
}