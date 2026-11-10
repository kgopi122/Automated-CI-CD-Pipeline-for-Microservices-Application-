package com.platform.cicd.auth;

import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.security.EncryptionService;
import com.platform.cicd.user.User;
import com.platform.cicd.user.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Optional;

@Service
@RequiredArgsConstructor
public class GithubAccountService {

    private final ConnectedGithubAccountRepository githubAccountRepository;
    private final UserRepository userRepository;
    private final EncryptionService encryptionService;

    @Transactional
    public ConnectedGithubAccount connectAccount(Long trustedUserId,
                                                 String githubUserId,
                                                 String githubUsername,
                                                 String rawAccessToken,
                                                 String rawRefreshToken,
                                                 Instant expiresAt,
                                                 String scope) {
        User user = userRepository.findById(trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found with id: " + trustedUserId));

        Optional<ConnectedGithubAccount> existingByGithubId = githubAccountRepository.findByGithubUserId(githubUserId);
        if (existingByGithubId.isPresent() && !existingByGithubId.get().getUser().getId().equals(trustedUserId)) {
            throw new ResourceConflictException("GitHub account is already linked to another platform user");
        }

        ConnectedGithubAccount account = githubAccountRepository.findByUserId(trustedUserId)
                .orElse(ConnectedGithubAccount.builder().user(user).build());

        account.setGithubUserId(githubUserId);
        account.setGithubUsername(githubUsername);
        account.setAccessTokenEncrypted(encryptionService.encrypt(rawAccessToken));
        account.setRefreshTokenEncrypted(rawRefreshToken != null ? encryptionService.encrypt(rawRefreshToken) : null);
        account.setTokenExpiresAt(expiresAt);
        account.setTokenScope(scope);

        ConnectedGithubAccount saved = githubAccountRepository.save(account);
        return sanitize(saved);
    }

    @Transactional(readOnly = true)
    public ConnectedGithubAccount getAccount(Long trustedUserId) {
        ConnectedGithubAccount account = githubAccountRepository.findByUserId(trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("No GitHub account connected for user id: " + trustedUserId));
        return sanitize(account);
    }

    @Transactional(readOnly = true)
    public String getDecryptedAccessToken(Long trustedUserId) {
        ConnectedGithubAccount account = githubAccountRepository.findByUserId(trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("No GitHub account connected for user id: " + trustedUserId));
        return encryptionService.decrypt(account.getAccessTokenEncrypted());
    }

    @Transactional(readOnly = true)
    public String getDecryptedRefreshToken(Long trustedUserId) {
        ConnectedGithubAccount account = githubAccountRepository.findByUserId(trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("No GitHub account connected for user id: " + trustedUserId));
        if (account.getRefreshTokenEncrypted() == null) {
            return null;
        }
        return encryptionService.decrypt(account.getRefreshTokenEncrypted());
    }

    @Transactional(readOnly = true)
    public boolean hasConnectedAccount(Long trustedUserId) {
        return githubAccountRepository.existsByUserId(trustedUserId);
    }

    @Transactional
    public void disconnectAccount(Long trustedUserId) {
        ConnectedGithubAccount account = githubAccountRepository.findByUserId(trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("No GitHub account connected for user id: " + trustedUserId));
        githubAccountRepository.delete(account);
    }

    private ConnectedGithubAccount sanitize(ConnectedGithubAccount source) {
        return ConnectedGithubAccount.builder()
                .id(source.getId())
                .user(source.getUser())
                .githubUserId(source.getGithubUserId())
                .githubUsername(source.getGithubUsername())
                .accessTokenEncrypted(null)
                .refreshTokenEncrypted(null)
                .tokenExpiresAt(source.getTokenExpiresAt())
                .tokenScope(source.getTokenScope())
                .createdAt(source.getCreatedAt())
                .updatedAt(source.getUpdatedAt())
                .build();
    }
}

