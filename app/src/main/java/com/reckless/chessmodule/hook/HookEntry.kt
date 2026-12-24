package com.reckless.chessmodule.hook

import com.highcapable.yukihookapi.annotation.xposed.YukiHookLibXposedEntry
import com.highcapable.yukihookapi.hook.log.YLog
import com.highcapable.yukihookapi.hook.xposed.YukiHookXposedModule
import com.highcapable.yukihookapi.hook.factory.configure
import com.highcapable.yukihookapi.hook.factory.encase

const val TARGET_CHESS = "com.chess"
const val TARGET_CHECKMATE = "com.splendapps.checkmate"

@YukiHookLibXposedEntry(
    targetApiVersion = 102,
    minApiVersion = 101,
    scope = [TARGET_CHESS, TARGET_CHECKMATE]
)
object HookEntry : YukiHookXposedModule {

    override fun onInit() = configure {
        logging {
            tag = "RecklessChess"
            level = YLog.Level.INFO
            recording = false
        }
        debug = false
        dataChannel = false
    }

    override fun onHook() = encase {
        loadApp(TARGET_CHESS) {
            YLog.info("HookEntry: $TARGET_CHESS loaded (process=$processName)")
            loadHooker(ChessHook)
        }
        loadApp(TARGET_CHECKMATE) {
            YLog.info("HookEntry: $TARGET_CHECKMATE loaded (process=$processName)")
            loadHooker(CheckmateHook)
        }
    }
}
