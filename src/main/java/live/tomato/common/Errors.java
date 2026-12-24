package live.tomato.common;
import java.time.Instant;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.http.converter.HttpMessageNotReadableException;

@RestControllerAdvice
public class Errors {
    public record ErrorBody(Instant timestamp,int status,String error,String message,String path) {
        public static ErrorBody of(HttpStatus status,String message,HttpServletRequest request) {
            return new ErrorBody(Instant.now(),status.value(),status.name(),message,request.getRequestURI());
        }
    }
    private ResponseEntity<ErrorBody> result(HttpStatus status,String message,HttpServletRequest request) {
        return ResponseEntity.status(status).body(ErrorBody.of(status,message,request));
    }
    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<ErrorBody> domain(ResponseStatusException e,HttpServletRequest r) {
        HttpStatus status=HttpStatus.valueOf(e.getStatusCode().value());
        if(status==HttpStatus.SERVICE_UNAVAILABLE)
            return ResponseEntity.status(status).header("Retry-After","3").body(ErrorBody.of(status,e.getReason(),r));
        return result(status,e.getReason()==null?status.getReasonPhrase():e.getReason(),r);
    }
    @ExceptionHandler({MethodArgumentNotValidException.class,HttpMessageNotReadableException.class,
        org.springframework.web.bind.MissingRequestHeaderException.class,org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class})
    ResponseEntity<ErrorBody> invalid(HttpServletRequest r) { return result(HttpStatus.BAD_REQUEST,"Invalid request data",r); }
    @ExceptionHandler(DataIntegrityViolationException.class)
    ResponseEntity<ErrorBody> conflict(DataIntegrityViolationException error,HttpServletRequest r) {
        if(error instanceof org.springframework.dao.DuplicateKeyException ||
            error.getMostSpecificCause() instanceof java.sql.SQLException sql &&
            java.util.Set.of("23505","23503","23514").contains(java.util.Objects.toString(sql.getSQLState(),"")))
            return result(HttpStatus.CONFLICT,"Record conflicts with existing data",r);
        return result(HttpStatus.INTERNAL_SERVER_ERROR,"Request could not be completed",r);
    }

    @ExceptionHandler({org.springframework.web.HttpRequestMethodNotSupportedException.class,
        org.springframework.web.HttpMediaTypeNotSupportedException.class,
        org.springframework.web.bind.MissingServletRequestParameterException.class,
        org.springframework.web.servlet.resource.NoResourceFoundException.class})
    ResponseEntity<ErrorBody> protocol(Exception error,HttpServletRequest request) throws Exception {
        if(!request.getRequestURI().startsWith("/api/")) throw error;
        var problem=(org.springframework.web.ErrorResponse)error;
        var status=HttpStatus.valueOf(problem.getStatusCode().value());
        return ResponseEntity.status(status).headers(problem.getHeaders())
            .body(ErrorBody.of(status,status.getReasonPhrase(),request));
    }
}
