package dev.aihub.mobile

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.aihub.core.ApiException
import dev.aihub.core.Department
import dev.aihub.core.Portrait
import dev.aihub.core.PortraitApi

/** Портрет: школа, вузы и языки. Только в памяти, выбранный вуз хранит сервер. */
class PortraitModel(app: HubApp) : Model(app) {
    var portrait by mutableStateOf<Portrait?>(null)
        private set

    fun refresh() = run("Собираю портрет") { portrait = ask { portrait() } }

    fun select(target: String?) = run("Меняю цель") { portrait = ask { select(target) } }

    private suspend fun ask(request: suspend PortraitApi.() -> Portrait): Portrait = try {
        connected(Department.STUDY, ::PortraitApi).request()
    } catch (e: ApiException) {
        require(e.status != 404) { "На сервере ещё нет портрета или этого вуза. Обнови сервер." }
        throw e
    }

    fun forget() {
        portrait = null; error = null
    }
}
