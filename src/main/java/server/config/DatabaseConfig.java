package server.config;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;

/** PostgreSQL/Supabase settings; credentials are never shipped in application resources. */
public final class DatabaseConfig {
    private final String url;
    private final Properties connectionProperties = new Properties();

    private DatabaseConfig(Properties settings) throws IOException {
        url = requiredValue(settings, "db.url", "LAB_DB_URL");
        if (!url.startsWith("jdbc:postgresql://")) {
            throw new IOException("db.url must be a PostgreSQL JDBC URL");
        }
        connectionProperties.setProperty("user", requiredValue(settings, "db.user", "LAB_DB_USER"));
        connectionProperties.setProperty("password", requiredValue(settings, "db.password", "LAB_DB_PASSWORD"));
        connectionProperties.setProperty("connectTimeout", "10");
        connectionProperties.setProperty("socketTimeout", "30");
        connectionProperties.setProperty("ApplicationName", "DoS Protection Lab Server");
    }

    public static DatabaseConfig load() throws IOException {
        Properties properties = new Properties();
        Path path = Path.of("config", "database.properties");
        if (Files.exists(path)) {
            try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                properties.load(reader);
            }
        }
        return new DatabaseConfig(properties);
    }

    public Connection connect() throws SQLException {
        return DriverManager.getConnection(url, connectionProperties);
    }

    private static String value(Properties settings, String key, String environment, String fallback) {
        String override = System.getenv(environment);
        return override == null ? settings.getProperty(key, fallback) : override;
    }

    private static String requiredValue(Properties settings, String key, String environment)
            throws IOException {
        String result = value(settings, key, environment, "");
        if (result == null || result.isBlank()) {
            throw new IOException("Missing database setting: " + key
                    + " (or environment variable " + environment + ")");
        }
        return result.strip();
    }
}
