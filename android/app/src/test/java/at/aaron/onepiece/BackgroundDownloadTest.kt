package at.aaron.onepiece

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.*
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.TimeUnit

/** Exercise the actual workers without creating an Activity or making real network requests. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BackgroundDownloadTest {
    private lateinit var context: Context
    private lateinit var settings: AppSettings
    private lateinit var manager: WorkManager

    @Before fun setup() {
        context = ApplicationProvider.getApplicationContext()
        settings = AppSettings(context)
        settings.prefs.edit().clear().commit()
        settings.keepCurrent = true
        Library(context).directory.listFiles()?.forEach { it.delete() }
        WorkManagerTestInitHelper.initializeTestWorkManager(context, Configuration.Builder()
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters) =
                    object : Worker(appContext, workerParameters) { override fun doWork() = Result.success() }
            }).build())
        manager = WorkManager.getInstance(context)
    }

    private fun client(status: Int, body: String) = OkHttpClient.Builder().addInterceptor { chain ->
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
            .code(status).message("Fixture").body(body.toResponseBody()).build()
    }.build()

    private fun factory(client: OkHttpClient) = object : WorkerFactory() {
        override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters): ListenableWorker =
            if (workerClassName == AutoCheckWorker::class.java.name) AutoCheckWorker(appContext, workerParameters, client)
            else DownloadWorker(appContext, workerParameters, client)
    }

    @Test fun scheduledCheckEnqueuesDownloadWithoutLaunchingActivity() = runBlocking {
        val worker = TestListenableWorkerBuilder<AutoCheckWorker>(context).setWorkerFactory(factory(client(200,
            "<script>window.__data = {\"categoryEntries\":[{\"number\":502}]};</script>"))).build()
        assertEquals(ListenableWorker.Result.success(), worker.doWork())
        val work = manager.getWorkInfosForUniqueWork(AutoUpdates.DOWNLOAD).get(10, TimeUnit.SECONDS).single()
        assertTrue(AutoUpdates.TAG in work.tags)
        assertEquals(NetworkType.UNMETERED, work.constraints.requiredNetworkType)
        assertTrue(settings.lastCheckAt > 0)
        assertTrue(settings.lastCheckResult.contains("502"))
    }

    @Test fun automaticDownloadNeverStartsForegroundServiceAndRetriesNetworkError() = runBlocking {
        val worker = TestListenableWorkerBuilder<DownloadWorker>(context)
            .setInputData(workDataOf("mode" to "auto", "start" to 502, "end" to 502))
            .setWorkerFactory(factory(client(503, "Unavailable"))).build()
        assertEquals(ListenableWorker.Result.retry(), worker.doWork())
        assertNull(context.getSystemService(NotificationManager::class.java).getNotificationChannel("downloads"))
        assertEquals(0, settings.downloadedThrough)
        assertTrue(settings.automaticDownloadResult.contains("503"))
        assertTrue(Library(context).files().isEmpty())
    }

    @Test fun existingChapterIsSkippedInBackgroundWithoutForegroundNotification() = runBlocking {
        File(Library(context).directory, "OnePiece_502.pdf").writeText("existing chapter")
        val worker = TestListenableWorkerBuilder<DownloadWorker>(context)
            .setInputData(workDataOf("mode" to "auto", "start" to 502, "end" to 502))
            .setWorkerFactory(factory(client(503, "Network must not be needed"))).build()
        assertTrue(worker.doWork() is ListenableWorker.Result.Success)
        assertEquals(502, settings.downloadedThrough)
        assertNull(context.getSystemService(NotificationManager::class.java).getNotificationChannel("downloads"))
    }
}
