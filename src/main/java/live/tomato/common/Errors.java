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
        return result(HttpStatus.valueOf(e.getStatusCode().value()),e.getReason(),r);
    }
    @ExceptionHandler({MethodArgumentNotValidException.class,HttpMessageNotReadableException.class,
        org.springframework.web.bind.MissingRequestHeaderException.class,org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class})
    ResponseEntity<ErrorBody> invalid(HttpServletRequest r) { return result(HttpStatus.BAD_REQUEST,"Invalid request data",r); }
    @ExceptionHandler(DataIntegrityViolationException.class)
    ResponseEntity<ErrorBody> conflict(HttpServletRequest r) { return result(HttpStatus.CONFLICT,"Record conflicts with existing data",r); }
}
