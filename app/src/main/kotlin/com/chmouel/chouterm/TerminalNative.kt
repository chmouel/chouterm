package com.chmouel.chouterm

internal object TerminalNative {
    init {
        System.loadLibrary("chouterm")
    }

    external fun version(): String
}
