package dev.aihub.mobile

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * Ссылка возврата aihub://auth/return?state=…. Открыть её может любой сайт, поэтому она умеет одно:
 * вернуть на экран приложение, если state принадлежит начатому входу. Кодов и ключей в ней нет.
 */
class ReturnActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if ((application as HubApp).accounts.returned(intent?.dataString)) {
            // Вкладка браузера лежит поверх MainActivity и закрывается вместе с этим переходом.
            val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            startActivity(Intent(this, MainActivity::class.java).addFlags(flags))
        }
        finish()
    }
}
