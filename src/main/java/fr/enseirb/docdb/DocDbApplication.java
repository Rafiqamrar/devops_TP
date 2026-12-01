package fr.enseirb.docdb;

import fr.enseirb.docdb.cli.DocDbCli;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.util.Arrays;

/**
 * Point d'entrée du jar ({@code java -jar target/docdb.jar}).
 * <ul>
 *   <li>{@code serve [options Spring]} : démarre Spring Boot (actuator pour l'instant, l'API REST viendra ensuite) ;</li>
 *   <li>toute autre commande : la CLI, <b>sans démarrer de contexte Spring</b>, ce qui garde un démarrage rapide pour le bench.</li>
 * </ul>
 */
@SpringBootApplication
public class DocDbApplication {

    public static void main(String[] args) {
        if (args.length > 0 && args[0].equals("serve")) {
            SpringApplication.run(DocDbApplication.class, Arrays.copyOfRange(args, 1, args.length));
            return;
        }
        DocDbCli.main(args);
    }
}
