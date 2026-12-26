package pt.sharancare.clean.data

/** Verificação/migração de dados locais em cada atualização da app. */
object DataHealth {
    const val SCHEMA_VERSION = 1
    const val BACKUP_VERSION = 1
    // Versão runtime: fonte única BuildConfig (Gradle). Sem constante
    // duplicada aqui — era ela que ficava stale (21 vs APK vc22).

    data class Status(
        val schemaVersion: Int = SCHEMA_VERSION,
        val lastCheckMs: Long = 0,
        val lastCheckAppVersion: String = "",
        val result: String = "Por verificar",
        val fuelCount: Int = 0,
        val tripCount: Int = 0,
        val invalidRecords: Int = 0,
        val lastBackupExportMs: Long = 0,
        val latestRecordMs: Long = 0,
    ) {
        val backupReminder: Boolean get() =
            latestRecordMs > 0 && (lastBackupExportMs == 0L || latestRecordMs > lastBackupExportMs)
    }

    fun needsCheck(lastCheckedVersionCode: Int, currentVersionCode: Int, storedSchema: Int): Boolean =
        lastCheckedVersionCode != currentVersionCode || storedSchema < SCHEMA_VERSION

    fun validateBackup(backupVersion: Int, schemaVersion: Int) {
        require(backupVersion in 1..BACKUP_VERSION) {
            "versão de cópia não suportada ($backupVersion)"
        }
        require(schemaVersion in 0..SCHEMA_VERSION) {
            "esquema de dados mais recente ($schemaVersion) do que a app suporta ($SCHEMA_VERSION)"
        }
    }

    enum class StartupSource { LOCAL, NUVEM }

    /** Arranque com a fonte mais recente; empate/antiga fica local. */
    fun chooseStartupSource(localLatestMs: Long, cloudExportedMs: Long): StartupSource =
        if (cloudExportedMs > localLatestMs) StartupSource.NUVEM else StartupSource.LOCAL

    const val NO_CLOUD_FILE_NOTE =
        "Autoriza o Drive uma vez em Configuração; depois a última sessão carrega sozinha."

    /** Sem tempo real, fundir sempre a cópia escolhida: a fusão é por
     *  registo/timestamp, por isso cópia velha nunca sobrescreve dados
     *  novos — e instalação nova (local vazio) recebe a última sessão. */
    fun shouldMergeCloud(hasCloudFile: Boolean, cloudExportedMs: Long): Boolean =
        hasCloudFile && cloudExportedMs > 0

    /** Fusão por registo: ganha o timestamp mais recente, nunca apaga. */
    fun incomingIsNewer(existingTsMs: Long, incomingTsMs: Long): Boolean =
        incomingTsMs > existingTsMs
}
