package com.mystipixel.royalbank.service;

import org.bukkit.configuration.file.YamlConfiguration;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

class SqliteBalanceMoverTest extends BalanceMoverScenarios {

    @Override
    void configureStorage(YamlConfiguration config) {
        config.set("storage.type", "SQLITE");
        config.set("storage.sqlite-file", "bank.db");
    }

    @Override
    Connection rawConnection() throws SQLException {
        return DriverManager.getConnection("jdbc:sqlite:" + folder.resolve("bank.db"));
    }
}
