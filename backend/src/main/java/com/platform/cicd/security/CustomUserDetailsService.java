package com.platform.cicd.security;

import com.platform.cicd.user.User;
import com.platform.cicd.user.UserRepository;
import com.platform.cicd.user.UserStatus;
import lombok.RequiredArgsConstructor;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.authentication.LockedException;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Service
@RequiredArgsConstructor
public class CustomUserDetailsService implements UserDetailsService {

    private final UserRepository userRepository;
    private final Map<Long, String> credentialStore = new ConcurrentHashMap<>();

    public void registerCredential(Long userId, String passwordHash) {
        if (userId != null && passwordHash != null) {
            credentialStore.put(userId, passwordHash);
            userRepository.findById(userId).ifPresent(user -> {
                if (user.getPasswordHash() == null || !user.getPasswordHash().equals(passwordHash)) {
                    user.setPasswordHash(passwordHash);
                    userRepository.save(user);
                }
            });
        }
    }

    @Override
    @Transactional(readOnly = true)
    public CustomUserDetails loadUserByUsername(String usernameOrEmail) throws UsernameNotFoundException {
        User user = userRepository.findByUsername(usernameOrEmail)
                .or(() -> userRepository.findByEmail(usernameOrEmail))
                .orElseThrow(() -> new UsernameNotFoundException("User not found with username/email: " + usernameOrEmail));

        return validateAndBuildUserDetails(user);
    }

    @Transactional(readOnly = true)
    public CustomUserDetails loadUserById(Long userId) throws UsernameNotFoundException {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new UsernameNotFoundException("User not found with id: " + userId));

        return validateAndBuildUserDetails(user);
    }

    private CustomUserDetails validateAndBuildUserDetails(User user) {
        if (user.getStatus() == UserStatus.SUSPENDED) {
            throw new LockedException("Account is suspended for user: " + user.getUsername());
        }
        if (user.getStatus() == UserStatus.DELETED) {
            throw new DisabledException("Account is deleted for user: " + user.getUsername());
        }
        if (user.getStatus() != UserStatus.ACTIVE) {
            throw new DisabledException("Account is inactive for user: " + user.getUsername());
        }

        String passwordHash = user.getPasswordHash();
        if (passwordHash == null || passwordHash.isBlank()) {
            passwordHash = credentialStore.getOrDefault(user.getId(), "");
        }
        return new CustomUserDetails(user, passwordHash);
    }
}

