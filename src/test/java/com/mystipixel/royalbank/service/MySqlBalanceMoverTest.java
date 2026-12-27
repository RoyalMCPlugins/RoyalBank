package com.mystipixel.royalbank.service;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.net.URI;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

// see MySqlTwoServersTest for the environment variables
@Tag("mysql")
@EnabledIfEnvironmentVariable(named = "ROYALBANK_TEST_MYSQL_URL", matches = ".+")
class MySqlBalanceMoverTest extends BalanceMoverScenarios {

    private static final String PROPERTIES = "useSSL=false&allowPublicKeyRetrieval=true";

    private final String name = "rbmove_" + UUID.randomUUID().toString().substring(0, 8);
    private boolean created;

    private static URI address() {
        return URI.create(System.getenv("ROYALBANK_TEST_MYSQL_URL").substring("jdbc:".length()));
    }

    private static int port() {
        return address().getPort() < 0 ? 3306 : address().getPort();
    }

    private static String user() {
        return System.getenv().getOrDefault("ROYALBANK_TEST_MYSQL_USER", "root");
    }

    private static String password() {
        return System.getenv().getOrDefault("ROYALBANK_TEST_MYSQL_PASSWORD", "");
    }

    private static Connection connect(String database) throws SQLException {
        return DriverManager.getConnection("jdbc:mysql://" + address().getHost() + ":" + port() + "/" + database + "?"
                + PROPERTIES, user(), password());
    }

    private static void onServer(String sql) throws SQLException {
        try (Connection connection = connect(""); Statement statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    @Override
    void configureStorage(YamlConfiguration config) throws Exception {
        if (!created) {
            created = true;
            onServer("CREATE DATABASE " + name);
        }
        config.set("storage.type", "MYSQL");
        config.set("storage.mysql.host", address().getHost());
        config.set("storage.mysql.port", port());
        config.set("storage.mysql.database", name);
        config.set("storage.mysql.username", user());
        config.set("storage.mysql.password", password());
        config.set("storage.mysql.properties", PROPERTIES);
        config.set("storage.mysql.pool-size", 4);
    }

    @Override
    Connection rawConnection() throws SQLException {
        return connect(name);
    }

    @Override
    void dropStorage() throws Exception {
        onServer("DROP DATABASE IF EXISTS " + name);
    }
}
