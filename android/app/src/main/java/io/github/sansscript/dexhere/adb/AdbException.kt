// Adapted from Shizuku (https://github.com/RikkaApps/Shizuku), Apache License 2.0.
package io.github.sansscript.dexhere.adb

open class AdbException : Exception {

    constructor(message: String, cause: Throwable?) : super(message, cause)
    constructor(message: String) : super(message)
    constructor(cause: Throwable) : super(cause)
    constructor()
}

class AdbInvalidPairingCodeException : AdbException()

class AdbKeyException(cause: Throwable) : AdbException(cause)
