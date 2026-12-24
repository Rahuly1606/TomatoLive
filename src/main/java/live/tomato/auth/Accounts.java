package live.tomato.auth;

import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class Accounts {
    private static final String SELECT="""
        select id,email,name,password_hash,role,evaluation_run,enabled from accounts
        """;
    private final JdbcClient db;

    Accounts(JdbcClient db) { this.db=db; }

    Optional<Account> findByEmail(String email) {
        return db.sql(SELECT+" where email=?").param(email).query(Account.class).optional();
    }

    Optional<Account> findById(UUID id) {
        return db.sql(SELECT+" where id=?").param(id).query(Account.class).optional();
    }

    Account insert(Account account) {
        db.sql("""
            insert into accounts(id,email,name,password_hash,role,evaluation_run,enabled)
            values(?,?,?,?,?,?,?)
            """).param(account.id()).param(account.email()).param(account.name()).param(account.passwordHash())
                .param(account.role().name()).param(6,account.evaluationRun(),java.sql.Types.OTHER)
                .param(7,account.enabled()).update();
        return account;
    }
}
