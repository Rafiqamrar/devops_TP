package fr.enseirb.docdb.api;

import fr.enseirb.docdb.engine.DocDbException;
import fr.enseirb.docdb.engine.DuplicateIdException;
import fr.enseirb.docdb.engine.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

/**
 * Les erreurs du moteur deviennent des codes HTTP, avec un corps JSON {@code {"status","error","message"}} :
 * <ul>
 *   <li>400 : requête invalide (JSON, filtre, opérateur, nom de champ…) ;</li>
 *   <li>404 : collection ou document inconnu ;</li>
 *   <li>409 : {@code _id} ou collection déjà présents, ou violation d'un index unique ;</li>
 *   <li>500 : erreur du moteur (disque…).</li>
 * </ul>
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    /** Collection ou document absent. */
    public static final class NotFoundException extends RuntimeException {
        public NotFoundException(String message) {
            super(message);
        }
    }

    @ExceptionHandler(NotFoundException.class)
    ResponseEntity<ApiModels.ApiError> notFound(NotFoundException e) {
        return error(HttpStatus.NOT_FOUND, e.getMessage());
    }

    @ExceptionHandler({DuplicateIdException.class, DuplicateKeyException.class, CollectionController.ConflictException.class})
    ResponseEntity<ApiModels.ApiError> conflict(RuntimeException e) {
        return error(HttpStatus.CONFLICT, e.getMessage());
    }

    @ExceptionHandler({IllegalArgumentException.class, HttpMessageNotReadableException.class})
    ResponseEntity<ApiModels.ApiError> badRequest(Exception e) {
        String message = e instanceof HttpMessageNotReadableException ? "corps JSON invalide" : e.getMessage();
        return error(HttpStatus.BAD_REQUEST, message);
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    ResponseEntity<ApiModels.ApiError> tooLarge(MaxUploadSizeExceededException e) {
        return error(HttpStatus.PAYLOAD_TOO_LARGE, "fichier trop gros");
    }

    @ExceptionHandler(DocDbException.class)
    ResponseEntity<ApiModels.ApiError> engine(DocDbException e) {
        return error(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage());
    }

    private static ResponseEntity<ApiModels.ApiError> error(HttpStatus status, String message) {
        return ResponseEntity.status(status).body(new ApiModels.ApiError(status.value(), status.getReasonPhrase(), message));
    }
}
