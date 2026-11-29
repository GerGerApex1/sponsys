package me.gergerapex1.sponsys.database

import me.gergerapex1.sponsys.Sponsys
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException

enum class DatabaseMethod(val method: String) {
    SQLITE("sqlite"),
    MYSQL("mysql")
}
class DatabaseConnector(val plugin: Sponsys) {
    // NOTE: the connection must NOT be wrapped in `.use {}` here - that closes it before the caller
    // ever gets to use it. DatabaseManager owns the connection and closes it in onDisable().
    fun connect(mode: DatabaseMethod): Connection? {
        when(mode) {
            DatabaseMethod.SQLITE -> {
                val dataFolder = plugin.dataFolder
                if(!dataFolder.exists()) dataFolder.mkdirs()
                val dbFile = File(dataFolder, "trustData.db")
                return try {
                    val connection = DriverManager.getConnection("jdbc:sqlite:" + dbFile.absolutePath)
                    connection.createStatement().use { stmt ->
                        // WAL lets the web server read while the game thread writes.
                        stmt.execute("PRAGMA journal_mode=WAL;")
                        stmt.execute("PRAGMA busy_timeout=5000;")
                    }
                    plugin.logger.info("Connected to SQLite successfully (${dbFile.name})")
                    connection
                } catch (e: SQLException) {
                    plugin.logger.severe(e.message)
                    null
                }
            }
            DatabaseMethod.MYSQL -> {
                val url = plugin.config.getString("settings.database.url")
                val username = plugin.config.getString("settings.database.username")
                val password = plugin.config.getString("settings.database.password")

                return try {
                    val connection = DriverManager.getConnection(url, username, password)
                    plugin.logger.info("Connected to MySQL Successfully")
                    connection
                } catch (e: SQLException) {
                    plugin.logger.severe(e.message)
                    null
                }
            }
        }
    }
}
