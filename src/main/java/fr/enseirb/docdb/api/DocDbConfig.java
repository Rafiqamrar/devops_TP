package fr.enseirb.docdb.api;

import fr.enseirb.docdb.engine.Database;
import fr.enseirb.docdb.engine.FsyncMode;
import fr.enseirb.docdb.engine.StoreOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.nio.file.Path;

/**
 * Le moteur vu par Spring : une seule {@link Database} pour tout le serveur, ouverte sur {@code DATA_DIR}.
 * <p>
 * Elle est fermée à l'arrêt du contexte ({@code destroyMethod = "close"}) : sur un SIGTERM (Docker, Kubernetes), Spring
 * ferme proprement les collections, ce qui force les derniers journaux sur le disque.
 */
@Configuration
public class DocDbConfig implements WebMvcConfigurer {

    @Value("${docdb.cors-origins:http://localhost:4200}")
    private String[] corsOrigins;

    @Bean(destroyMethod = "close")
    public Database database(@Value("${docdb.data-dir}") String dataDir, @Value("${docdb.fsync:always}") String fsync) {
        return new Database(Path.of(dataDir), StoreOptions.of(FsyncMode.parse(fsync)));
    }

    /** L'interface Angular en développement ({@code ng serve} sur le port 4200) peut appeler l'API directement. */
    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/**").allowedOrigins(corsOrigins).allowedMethods("GET", "POST", "PUT", "PATCH", "DELETE");
    }
}
