package live.tomato.common;
import java.time.Instant;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.validation.FieldError;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import tools.jackson.databind.exc.MismatchedInputException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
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
    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<ErrorBody> invalid(MethodArgumentNotValidException e,HttpServletRequest r) {
        var errors=new TreeMap<String,String>();
        for(FieldError field:e.getBindingResult().getFieldErrors()) {
            String name=field.getField();
            String code=field.getCode();
            if("NotBlank".equals(code) || "NotNull".equals(code) || "NotEmpty".equals(code)) {
                errors.put(name,name+" is required"+("NotEmpty".equals(code)?" and must not be empty":""));
            } else if("Size".equals(code) && field.contains(jakarta.validation.ConstraintViolation.class)
                    && field.unwrap(jakarta.validation.ConstraintViolation.class).getConstraintDescriptor().getAnnotation()
                        instanceof jakarta.validation.constraints.Size size && size.min()==0) {
                String unit=field.getRejectedValue() instanceof CharSequence?" characters":" entries";
                errors.putIfAbsent(name,name+" must contain at most "+size.max()+unit);
            } else {
                errors.putIfAbsent(name,name+" "+field.getDefaultMessage());
            }
        }
        String message=errors.values().stream().limit(5).collect(java.util.stream.Collectors.joining("; "));
        return result(HttpStatus.BAD_REQUEST,errors.isEmpty()?"Invalid request body":message,r);
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    ResponseEntity<ErrorBody> missingHeader(MissingRequestHeaderException e,HttpServletRequest r) {
        return result(HttpStatus.BAD_REQUEST,"Missing required header: "+e.getHeaderName(),r);
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<ErrorBody> wrongParameter(MethodArgumentTypeMismatchException e,HttpServletRequest r) {
        return result(HttpStatus.BAD_REQUEST,e.getName()+" "+expectedType(e.getRequiredType()),r);
    }

    private static String expectedType(Class<?> type) {
        if(type==UUID.class) return "must be a valid UUID";
        if(type==Instant.class) return "must be an ISO 8601 timestamp with a time zone";
        if(type==boolean.class || type==Boolean.class) return "must be true or false";
        if(type==long.class || type==Long.class || type==int.class || type==Integer.class) return "must be an integer";
        if(type==double.class || type==Double.class) return "must be a number";
        if(type==String.class) return "must be a string";
        if(type!=null && java.util.Collection.class.isAssignableFrom(type)) return "must be an array";
        return "has an invalid format";
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<ErrorBody> unreadable(HttpMessageNotReadableException e,HttpServletRequest r) {
        String message="A valid JSON request body is required. Check the syntax and field types.";
        if(e.getCause() instanceof MismatchedInputException mismatch) {
            // Never return parser messages or rejected values, which can include credentials.
            var path=new StringBuilder();
            for(var part:mismatch.getPath()) {
                if(part.getIndex()>=0) path.append('[').append(part.getIndex()).append(']');
                else if(part.getPropertyName()!=null && part.getPropertyName().matches("[a-zA-Z_]{1,64}")) {
                    if(!path.isEmpty()) path.append('.');
                    path.append(part.getPropertyName());
                }
            }
            if(!path.isEmpty()) message=path+" "+expectedType(mismatch.getTargetType());
            if("role".contentEquals(path)) message="role must be CUSTOMER, RESTAURANT or RIDER";
        }
        return result(HttpStatus.BAD_REQUEST,message,r);
    }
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
        String message=error instanceof org.springframework.web.bind.MissingServletRequestParameterException missing
            ?"Missing required parameter: "+missing.getParameterName():status.getReasonPhrase();
        return ResponseEntity.status(status).headers(problem.getHeaders())
            .body(ErrorBody.of(status,message,request));
    }
}
