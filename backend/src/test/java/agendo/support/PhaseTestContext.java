package agendo.support;

import agendo.AgendoApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

public final class PhaseTestContext {
    private static final Pattern LOOPBACK_MYSQL =
            Pattern.compile("jdbc:mysql://(?:127\\.0\\.0\\.1|localhost):[0-9]+/");

    private final String jdbcUrl;
    private final String username;
    private final String password;

    private PhaseTestContext(String jdbcUrl, String username, String password) {
        this.jdbcUrl = jdbcUrl;
        this.username = username;
        this.password = password;
    }

    public static PhaseTestContext emptyMySql() throws SQLException {
        String server = System.getenv("AGENDO_TEST_MYSQL_SERVER");
        if (server == null || !LOOPBACK_MYSQL.matcher(server).matches()) {
            throw new IllegalStateException("Set AGENDO_TEST_MYSQL_SERVER to an isolated loopback MySQL 8.4 server, for example jdbc:mysql://127.0.0.1:24387/");
        }
        String username = System.getenv().getOrDefault("AGENDO_TEST_MYSQL_USER", "root");
        String password = System.getenv().getOrDefault("AGENDO_TEST_MYSQL_PASSWORD", "");
        String schema = "agendo_test_" + UUID.randomUUID().toString().replace("-", "");
        try (var connection = DriverManager.getConnection(server, username, password);
             var statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE " + schema + " CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
        }
        return new PhaseTestContext(server + schema + "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true",
                username, password);
    }

    public ConfigurableApplicationContext start(String... options) {
        return startWith(null, options);
    }

    public ConfigurableApplicationContext startWith(Class<?> fixture, String... options) {
        List<String> arguments = new ArrayList<>(List.of(
                "--server.address=127.0.0.1",
                "--server.port=0",
                "--spring.datasource.url=" + jdbcUrl,
                "--spring.datasource.username=" + username,
                "--spring.datasource.password=" + password,
                "--spring.main.banner-mode=off",
                "--agendo.reminders.background=false",
                "--agendo.public-origin=" + PhaseHttp.ORIGIN,
                "--spring.datasource.hikari.transaction-isolation=TRANSACTION_READ_COMMITTED"
        ));
        arguments.addAll(List.of(options));
        var application = new SpringApplicationBuilder(AgendoApplication.class);
        if (fixture != null) {
            application.sources(fixture);
        }
        return application.run(arguments.toArray(String[]::new));
    }

    public static JdbcTemplate jdbc(ConfigurableApplicationContext application) {
        return application.getBean(JdbcTemplate.class);
    }

    public static org.springframework.beans.factory.config.BeanFactoryPostProcessor replaceProviders(String... names) {
        return factory -> {
            var definitions = (org.springframework.beans.factory.support.BeanDefinitionRegistry) factory;
            for (var name : names) {
                if (definitions.containsBeanDefinition(name)) definitions.removeBeanDefinition(name);
            }
        };
    }
}
