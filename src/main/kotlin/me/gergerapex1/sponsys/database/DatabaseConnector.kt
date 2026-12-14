package me.gergerapex1.sponsys.database

import java.io.File
import java.sql.Connection
import java.sql.Driver
import java.sql.DriverManager
import java.sql.SQLException
import java.util.Properties

enum class DatabaseMethod(val method: String) {
    SQLITE("sqlite"),
    MYSQL("mysql")
}

/**
 * Platform-neutral database connection configuration shared by Paper and Velocity.
 */
data class DatabaseConfig(
    val dataFolder: File,
    val sqliteFileOverride: File? = null,
    val mysqlUrl: String = "",
    val mysqlUsername: String = "",
    val mysqlPassword: String = "",
    val logInfo: (String) -> Unit,
    val logError: (String) -> Unit
)

class DatabaseConnector(private val dbConfig: DatabaseConfig) {

    // NOTE: the connection must NOT be wrapped in `.use {}` here - that closes it before the caller
    // ever gets to use it. DatabaseManager owns the connection and closes it in onDisable()/shutdown.
    fun connect(mode: DatabaseMethod): Connection? {
        return when (mode) {
            DatabaseMethod.SQLITE -> {
                val dbFile = dbConfig.sqliteFileOverride ?: File(dbConfig.dataFolder, "trustData.db")
                val parent = dbFile.parentFile
                if (parent != null && !parent.exists()) parent.mkdirs()
                val jdbcUrl = "jdbc:sqlite:${dbFile.absolutePath}"
                try {
                    val connection = openConnection(jdbcUrl, Properties(), listOf("org.sqlite.JDBC"))
                    connection.createStatement().use { stmt ->
                        // WAL lets the web server and Velocity/Paper read concurrently with writes.
                        stmt.execute("PRAGMA journal_mode=WAL;")
                        stmt.execute("PRAGMA busy_timeout=5000;")
                    }
                    dbConfig.logInfo("Connected to SQLite successfully (${dbFile.absolutePath})")
                    connection
                } catch (e: SQLException) {
                    dbConfig.logError("Failed to connect to SQLite (${dbFile.absolutePath}): ${e.message}")
                    null
                }
            }

            DatabaseMethod.MYSQL -> {
                val url = dbConfig.mysqlUrl
                val props = Properties().apply {
                    if (dbConfig.mysqlUsername.isNotEmpty()) setProperty("user", dbConfig.mysqlUsername)
                    if (dbConfig.mysqlPassword.isNotEmpty()) setProperty("password", dbConfig.mysqlPassword)
                }
                try {
                    val connection = openConnection(
                        url,
                        props,
                        listOf("com.mysql.cj.jdbc.Driver", "com.mysql.jdbc.Driver", "org.mariadb.jdbc.Driver")
                    )
                    dbConfig.logInfo("Connected to MySQL/MariaDB successfully")
                    connection
                } catch (e: SQLException) {
                    dbConfig.logError("Failed to connect to MySQL/MariaDB: ${e.message}")
                    null
                }
            }
        }
    }

    private fun openConnection(url: String, props: Properties, driverClasses: List<String>): Connection {
        for (cls in driverClasses) {
            try {
                Class.forName(cls, true, javaClass.classLoader)
            } catch (_: Throwable) {
            }
        }
        return try {
            if (props.isEmpty) DriverManager.getConnection(url) else DriverManager.getConnection(url, props)
        } catch (firstErr: SQLException) {
            // Fallback for isolated plugin classloaders (e.g. Velocity) where DriverManager's caller check
            // may skip drivers loaded inside the plugin jar.
            for (cls in driverClasses) {
                val directConn = runCatching {
                    val driver = Class.forName(cls, true, javaClass.classLoader)
                        .getDeclaredConstructor()
                        .newInstance() as Driver
                    if (driver.acceptsURL(url)) driver.connect(url, props) else null
                }.getOrNull()
                if (directConn != null) return directConn
            }
            throw firstErr
        }
    }
}
