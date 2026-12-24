package network.lapis.cloud.server.backup

/** A fixed content key for tests: the export services default to an OMITTED bundle without one, and a restore of OMITTED needs an acknowledgement. */
object TestBackupKeys {
    val keys: BackupContentKeys = BackupContentKeys.of(current = ByteArray(32) { (it + 1).toByte() })
    val otherKeys: BackupContentKeys = BackupContentKeys.of(current = ByteArray(32) { (it + 101).toByte() })
}
