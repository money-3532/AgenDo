package agendo.support;

import agendo.AgendoApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.boot.web.server.context.WebServerApplicationContext;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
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

    public ConfigurableApplicationContext startAtSchema(String version, String... options) {
        var arguments = arguments();
        arguments.add("--spring.flyway.target=" + version);
        arguments.addAll(List.of(options));
        return new SpringApplicationBuilder(AgendoApplication.class)
                .initializers(context -> context.addBeanFactoryPostProcessor(
                        replaceProviders("operationRestartReconciliation")))
                .run(arguments.toArray(String[]::new));
    }

    public ConfigurableApplicationContext startWith(Class<?> fixture, String... options) {
        var arguments = arguments();
        arguments.addAll(List.of(options));
        var application = new SpringApplicationBuilder(AgendoApplication.class);
        if (fixture != null) {
            application.sources(fixture);
        }
        return application.run(arguments.toArray(String[]::new));
    }

    private List<String> arguments() {
        return new ArrayList<>(List.of(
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
    }

    public ChildProcess fork(Path log) throws Exception {
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                PhaseTestContext.class.getName()));
        command.addAll(arguments());
        var builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().put("CLASSPATH", System.getProperty("surefire.test.class.path"));
        var process = builder.start();
        var port = Pattern.compile("(?m)^PHASE_TEST_PORT=(\\d+)").matcher("");
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
            while (process.isAlive() && System.nanoTime() < deadline) {
                if (port.reset(Files.readString(log, java.nio.charset.StandardCharsets.ISO_8859_1)).find()) {
                    return new ChildProcess(process, new PhaseHttp(Integer.parseInt(port.group(1))));
                }
                Thread.sleep(50);
            }
            throw new IllegalStateException("Test application did not start. See " + log);
        } catch (Exception failure) {
            process.destroyForcibly();
            throw failure;
        }
    }

    public static void main(String[] arguments) {
        var application = new SpringApplicationBuilder(AgendoApplication.class).run(arguments);
        System.out.println("PHASE_TEST_PORT=" + ((WebServerApplicationContext) application).getWebServer().getPort());
    }

    public record ChildProcess(Process process, PhaseHttp http) implements AutoCloseable {
        @Override
        public void close() throws InterruptedException {
            process.destroyForcibly();
            if (!process.waitFor(10, TimeUnit.SECONDS)) throw new IllegalStateException("Test application did not exit");
        }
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
