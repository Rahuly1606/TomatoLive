package live.tomato.config;

import java.io.*;
import java.lang.reflect.Type;
import org.springframework.core.MethodParameter;
import org.springframework.http.*;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;

@ControllerAdvice(basePackages="live.tomato")
class BodyLimit extends RequestBodyAdviceAdapter {
    private static final int MAX_BYTES=128*1024;

    @Override public boolean supports(MethodParameter parameter,Type type,Class<? extends HttpMessageConverter<?>> converter) {
        return true;
    }

    @Override public HttpInputMessage beforeBodyRead(HttpInputMessage input,MethodParameter parameter,Type type,
            Class<? extends HttpMessageConverter<?>> converter) throws IOException {
        var headers=input.getHeaders();
        if(headers.getContentLength()>MAX_BYTES) throw tooLarge();
        // Chunked requests may have no declared size. Preserve exact webhook bytes.
        byte[] bytes=input.getBody().readNBytes(MAX_BYTES+1);
        if(bytes.length>MAX_BYTES) throw tooLarge();
        return new HttpInputMessage() {
            private final InputStream stream=new ByteArrayInputStream(bytes);
            public HttpHeaders getHeaders() { return headers; }
            public InputStream getBody() { return stream; }
        };
    }
    private ResponseStatusException tooLarge() {
        return new ResponseStatusException(HttpStatus.valueOf(413),"Request body exceeds 128 KiB");
    }
}
