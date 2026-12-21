package live.tomato.auth;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.*;
interface Accounts extends JpaRepository<Account,UUID> {
    Optional<Account> findByEmail(String email);
}
