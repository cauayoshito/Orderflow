package com.orderflowapi.security;

import com.orderflowapi.entity.User;
import com.orderflowapi.repository.UserRepository;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * Resolves who is calling from the authenticated principal (the JWT), never
 * from ids sent by the client.  Customer endpoints use it to scope every read
 * and write to the caller's own customer profile.
 */
@Component
public class CurrentUser {

    private static final String ADMIN_AUTHORITY = "ROLE_ADMIN";

    private final UserRepository userRepository;

    public CurrentUser(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    public boolean isAdmin(Authentication authentication) {
        return authentication != null && authentication.getAuthorities().stream()
                .anyMatch(a -> ADMIN_AUTHORITY.equals(a.getAuthority()));
    }

    /**
     * Customer profile id of the authenticated user.
     *
     * @throws ResponseStatusException 403 if the account has no customer profile
     */
    public Long requireCustomerId(Authentication authentication) {
        if (authentication == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        User user = userRepository.findByUsername(authentication.getName())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN,
                        "Authenticated user not found"));
        if (user.getCustomer() == null) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "This account has no customer profile");
        }
        return user.getCustomer().getId();
    }
}
