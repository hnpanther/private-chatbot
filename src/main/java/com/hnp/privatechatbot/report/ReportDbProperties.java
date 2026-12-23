package com.hnp.privatechatbot.report;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * {@code app.report-db.*}: the single external database that approved reports may read.
 * A change takes effect after a restart. The password is never logged or shown.
 */
@ConfigurationProperties(prefix = "app.report-db")
@Getter
@Setter
public class ReportDbProperties {

    /** Supported products with the JDBC URL prefix and the driver of each. */
    public enum Type {
        POSTGRESQL("jdbc:postgresql:", "org.postgresql.Driver"),
        SQLSERVER("jdbc:sqlserver:", "com.microsoft.sqlserver.jdbc.SQLServerDriver"),
        ORACLE("jdbc:oracle:", "oracle.jdbc.OracleDriver"),
        MYSQL("jdbc:mysql:", "com.mysql.cj.jdbc.Driver");

        final String urlPrefix;
        final String driver;

        Type(String urlPrefix, String driver) {
            this.urlPrefix = urlPrefix;
            this.driver = driver;
        }
    }

    private boolean enabled;
    private Type type = Type.POSTGRESQL;
    private String url = "";
    private String username = "";
    private String password = "";

    /** Longest wait for a free or new connection. */
    private Duration connectTimeout = Duration.ofSeconds(5);

    /** Longest run of one report. */
    private Duration queryTimeout = Duration.ofSeconds(10);

    /** Row limit of a report without its own limit, and the upper bound of that limit. */
    private int maxRows = 200;

    /** Connections are few on purpose, so that chat cannot load the business system. */
    private int poolSize = 4;
}
