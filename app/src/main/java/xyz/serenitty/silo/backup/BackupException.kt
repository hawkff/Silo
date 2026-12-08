package xyz.serenitty.silo.backup

enum class BackupError {
    MALFORMED,
    TOO_LARGE,
    UNSUPPORTED_VERSION,
    KDF_PARAMETERS,
    PASSWORD_REQUIRED,
    /** Authentication failed; a wrong password and a modified file cannot be told apart. */
    WRONG_PASSWORD_OR_TAMPERED,
    INVALID_PACKAGE_NAME,
    INVALID_SETTING,
    WRITE_FAILED,
    /** The backup was cancelled after leaving documents it could not remove. */
    CANCELLED,
    /** The work profile did not answer, so its part of the configuration could not be read or applied. */
    WORK_PROFILE_UNAVAILABLE,
    /** Silo no longer holds read and write access to the automatic backup folder. */
    FOLDER_UNAVAILABLE,
}

class BackupException(val error: BackupError, message: String, cause: Throwable? = null) :
    Exception(message, cause)
