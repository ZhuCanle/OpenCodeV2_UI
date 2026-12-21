package com.zhucanle.opencodev2.ide.session

/** Safe to display or record without exposing Git output or workspace paths. */
internal enum class StageResult(val message: String) {
    SUCCESS("Changes staged."),
    CHANGED("The file changed on disk. Review the latest changes before staging."),
    UNSAVED("Save the unsaved editor changes before continuing."),
    EXPIRED("This review expired. Open the current review."),
    UNSAFE("Cannot verify this file or its review. Check the path and file contents."),
    NO_REPOSITORY("No Git repository found. Check the working directory."),
    INDEX_CONFLICT("The Git index conflicts with this change. Inspect the staged paths and resolve conflicts."),
    IGNORED("Git ignores this path. Check the repository ignore rules."),
    LOCKED("The Git index is locked. Wait for other Git operations to finish and retry."),
    TIMEOUT("Git timed out. Check the index and Git filters before retrying."),
    UNKNOWN("Staging failed. Check Git status and the repository configuration.")
}
