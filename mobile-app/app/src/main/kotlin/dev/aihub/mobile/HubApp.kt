package dev.aihub.mobile

import android.app.Application
import android.content.Context
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import dev.aihub.core.GoogleSignIn
import dev.aihub.core.Owner
import dev.aihub.core.Storage
import java.io.File
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Хранилище и модели живут, пока жив процесс, а не экран: задача на несколько минут
 * не обрывается от поворота телефона или кнопки "Назад".
 */
open class HubApp : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    val storage by lazy { Storage(File(filesDir, "hub"), ::vaultKey, ::now) }
    val connection by lazy { ConnectionModel(this) }
    val accounts by lazy { AccountsModel(this) }
    val coding by lazy { CodingModel(this) }
    val study by lazy { StudyModel(this) }
    val languages by lazy { LanguageModel(this) }
    val feed by lazy { FeedModel(this) }
    val portrait by lazy { PortraitModel(this) }
    val daily by lazy { DailyModel(this) }

    /** Идёт стирание: новые запросы не начинаются. Меняется только в главном потоке. */
    var wiping = false

    /** Подменяются в тестах: в Robolectric нет Android Keystore. */
    protected open fun vaultKey(owner: Owner): SecretKey = KeystoreKeys.get(owner)
    open fun forgetKeys() = KeystoreKeys.clear()
    open fun now(): Long = System.currentTimeMillis()
    /** Для отсчётов: перевод часов на него не действует. */
    open fun elapsed(): Long = SystemClock.elapsedRealtime()

    /** Подменяется в тестах. */
    open val googleTokenUrl get() = GoogleSignIn.TOKEN_URL

    override fun onCreate() {
        super.onCreate()
        DailyCleanup.schedule(this)
    }
}

/** Отдельный неизвлекаемый ключ AES-256 на каждый отдел и на ADMIN_TOKEN. */
object KeystoreKeys {
    private const val PROVIDER = "AndroidKeyStore"
    private val cache = ConcurrentHashMap<Owner, SecretKey>()

    fun get(owner: Owner): SecretKey = synchronized(this) {
        cache.getOrPut(owner) {
            val alias = "aihub.${owner.id}"
            val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
            store.getKey(alias, null) as SecretKey? ?: generate(alias)
        }
    }

    /** После стирания данных ключи больше не нужны, а повреждённый ключ заменится новым. */
    fun clear() = synchronized(this) {
        cache.clear()
        val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
        store.aliases().toList().filter { it.startsWith("aihub.") }.forEach(store::deleteEntry)
    }

    private fun generate(alias: String): SecretKey {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).apply { init(spec) }.generateKey()
    }
}

/** Фоновая очистка Daily раз в час, в том числе после перезагрузки и без сети. */
class DailyCleanup(context: Context, parameters: WorkerParameters) : Worker(context, parameters) {
    override fun doWork(): Result {
        val app = applicationContext as HubApp
        app.storage.daily.purge()
        app.daily.reload()
        return Result.success()
    }

    companion object {
        const val NAME = "daily-cleanup"

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<DailyCleanup>(1, TimeUnit.HOURS).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
