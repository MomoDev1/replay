package expo.modules.relayssh

// In the app SshError is an Expo CodedException (RelaySshModule.kt); the same shape without Expo.
class SshError(val code: String, message: String, cause: Throwable? = null) : Exception(message, cause)
