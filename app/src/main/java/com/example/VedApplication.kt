package com.example

import android.app.Application
import com.example.di.AppContainer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Application class holding lazy singleton dependencies for Ved and warming up the anonymous
 * Supabase session in the background when configured.
 */
class VedApplication : Application() {
  val container: AppContainer by lazy { AppContainer(this) }
  private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  override fun onCreate() {
    super.onCreate()
    appScope.launch {
      container.supabaseStorageManager.warmUpAnonymousSession()
    }
  }
}
