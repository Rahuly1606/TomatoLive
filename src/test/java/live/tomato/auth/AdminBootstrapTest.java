package live.tomato.auth;

import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class AdminBootstrapTest {
    @Test void bootstrapRejectsCredentialsThatCannotPassLogin() {
        var accounts=mock(Accounts.class);
        var encoder=mock(BCryptPasswordEncoder.class);
        try(var factory=jakarta.validation.Validation.buildDefaultValidatorFactory()) {
            var bootstrap=new AdminBootstrap();
            var validator=factory.getValidator();
            for(String email:new String[]{"@","missing-domain@","a".repeat(250)+"@example.test"}) {
                assertThatThrownBy(()->bootstrap.bootstrapAdmin(accounts,encoder,validator,email,"x".repeat(20)).run(null))
                    .isInstanceOf(IllegalArgumentException.class);
            }
            for(String password:new String[]{" ".repeat(20),"x".repeat(15),"é".repeat(37)}) {
                assertThatThrownBy(()->bootstrap.bootstrapAdmin(accounts,encoder,validator,"ops@example.test",password).run(null))
                    .isInstanceOf(IllegalArgumentException.class);
            }
            verifyNoInteractions(accounts,encoder);
        }
    }
}
