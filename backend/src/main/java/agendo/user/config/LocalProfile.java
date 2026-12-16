package agendo.user.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import jakarta.servlet.http.HttpServletRequest;
import java.net.InetAddress;
import java.net.UnknownHostException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

@Configuration(proxyBeanMethods = false)
@Profile("local & !integration")
public class LocalProfile {
    private static final Pattern LOOPBACK_DATABASE = Pattern.compile(
            "jdbc:mysql://(?:127\\.0\\.0\\.1|localhost)(?::[0-9]+)?/[^/]+");

    @Bean
    ApplicationRunner localFiles(@Value("${agendo.files.root:./ops/local/data/files}") String root) {
        return args -> Files.createDirectories(Path.of(root).toAbsolutePath().normalize());
    }

    @Bean
    ApplicationRunner localDemoAccounts(JdbcTemplate jdbc, PasswordEncoder passwords,
                                        @Value("${spring.datasource.url}") String databaseUrl,
                                        @Value("${agendo.demo.password:}") String password) {
        return args -> {
            if (password.isEmpty()) {
                return;
            }
            if (!LOOPBACK_DATABASE.matcher(databaseUrl).matches()) {
                throw new IllegalArgumentException("Demo accounts require a loopback database");
            }
            if (password.codePointCount(0, password.length()) > 128) {
                throw new IllegalArgumentException("The demo account password exceeds 128 characters");
            }
            for (String username : List.of("phase01_a", "phase01_b")) {
                jdbc.update("""
                        INSERT INTO user_account(login_name,password_hash,created_at)
                        VALUES (?,?,UTC_TIMESTAMP(3)) ON DUPLICATE KEY UPDATE id = id
                        """, username, passwords.encode(password));
            }
        };
    }
}

@RestController
@Profile("local & !integration")
final class LocalReadinessController {
    private final ApplicationAvailability availability;
    private final JdbcTemplate jdbc;

    LocalReadinessController(ApplicationAvailability availability, JdbcTemplate jdbc) {
        this.availability = availability;
        this.jdbc = jdbc;
    }

    @GetMapping("/internal/ready")
    ResponseEntity<Void> readiness(HttpServletRequest request) throws UnknownHostException {
        if (!InetAddress.getByName(request.getRemoteAddr()).isLoopbackAddress()) {
            return ResponseEntity.notFound().build();
        }
        if (availability.getReadinessState() != ReadinessState.ACCEPTING_TRAFFIC) {
            return ResponseEntity.status(503).build();
        }
        try {
            jdbc.queryForObject("SELECT 1", Integer.class);
            return ResponseEntity.ok().build();
        } catch (DataAccessException unavailable) {
            return ResponseEntity.status(503).build();
        }
    }
}
