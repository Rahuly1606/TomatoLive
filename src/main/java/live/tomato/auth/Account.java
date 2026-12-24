package live.tomato.auth;
import jakarta.persistence.*;
import java.util.UUID;

@Entity
@Table(name="accounts")
public class Account {
    public enum Role { CUSTOMER, RESTAURANT, RIDER, ADMIN }
    @Id UUID id;
    String email;
    String name;
    @Column(name="password_hash") String passwordHash;
    @Enumerated(EnumType.STRING) Role role;
    @Column(name="evaluation_run",updatable=false) UUID evaluationRun;
    boolean enabled;
    protected Account() {}
    Account(String email, String name, String hash, Role role) {
        this.id = UUID.randomUUID();
        this.email = email;
        this.name = name;
        this.passwordHash = hash;
        this.role = role;
        this.enabled = true;
    }
}
