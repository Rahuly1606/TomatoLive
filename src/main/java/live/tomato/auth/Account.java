package live.tomato.auth;

import java.util.UUID;

public record Account(UUID id,String email,String name,String passwordHash,Role role,UUID evaluationRun,boolean enabled) {
    @Override public String toString() { return "Account["+id+"]"; }

    public enum Role { CUSTOMER, RESTAURANT, RIDER, ADMIN }

    Account(String email,String name,String hash,Role role) {
        this(UUID.randomUUID(),email,name,hash,role,null,true);
    }
}
