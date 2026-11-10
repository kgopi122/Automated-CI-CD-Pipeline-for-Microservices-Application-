package com.platform.cicd.security;

import com.platform.cicd.auth.ConnectedGithubAccount;
import com.platform.cicd.auth.ConnectedGithubAccountRepository;
import com.platform.cicd.auth.GithubAccountService;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.repository.RepositoryConfiguration;
import com.platform.cicd.repository.RepositoryConfigurationRepository;
import com.platform.cicd.repository.RepositoryConfigurationService;
import com.platform.cicd.repository.RepositoryRepository;
import com.platform.cicd.repository.RepositoryService;
import com.platform.cicd.user.User;
import com.platform.cicd.user.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class CredentialManagementEncryptionTest {

    private static final String TEST_KEY = "0123456789abcdef0123456789abcdef";

    @Mock
    private ConnectedGithubAccountRepository githubAccountRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private RepositoryRepository repositoryRepository;

    @Mock
    private RepositoryConfigurationRepository configurationRepository;

    private EncryptionService encryptionService;
    private GithubAccountService githubAccountService;
    private RepositoryService repositoryService;
    private RepositoryConfigurationService configurationService;

    private User testUser;
    private Repository testRepository;
    private RepositoryConfiguration testConfig;

    @BeforeEach
    void setUp() {
        encryptionService = new EncryptionService(TEST_KEY);
        githubAccountService = new GithubAccountService(githubAccountRepository, userRepository, encryptionService);
        repositoryService = new RepositoryService(repositoryRepository, userRepository, encryptionService);
        configurationService = new RepositoryConfigurationService(configurationRepository, encryptionService);

        testUser = User.builder().id(100L).email("dev@test.com").username("testdev").build();
        testRepository = Repository.builder().id(200L).user(testUser).repoName("app").fullName("testdev/app").build();
        testConfig = RepositoryConfiguration.builder().id(300L).repository(testRepository).build();
    }

    @Test
    @DisplayName("GithubAccountService: Should encrypt tokens before persistence and never expose them in returned objects")
    void testGithubTokensEncryptedAndSanitized() {
        String rawAccessToken = "ghp_secure_personal_access_token_12345";
        String rawRefreshToken = "ghr_secure_refresh_token_67890";

        when(userRepository.findById(100L)).thenReturn(Optional.of(testUser));
        when(githubAccountRepository.findByGithubUserId("gh-1")).thenReturn(Optional.empty());
        when(githubAccountRepository.findByUserId(100L)).thenReturn(Optional.empty());

        ArgumentCaptor<ConnectedGithubAccount> captor = ArgumentCaptor.forClass(ConnectedGithubAccount.class);
        when(githubAccountRepository.save(captor.capture())).thenAnswer(invocation -> invocation.getArgument(0));

        // Execute connectAccount
        ConnectedGithubAccount response = githubAccountService.connectAccount(
                100L, "gh-1", "octocat", rawAccessToken, rawRefreshToken, Instant.now(), "repo,read:user"
        );

        // 1. Verify response object is completely sanitized (tokens are stripped to null)
        assertNotNull(response);
        assertNull(response.getAccessTokenEncrypted(), "Returned object must never contain encrypted access token");
        assertNull(response.getRefreshTokenEncrypted(), "Returned object must never contain encrypted refresh token");

        // 2. Verify persisted entity contains AES-256-GCM versioned ciphertext
        ConnectedGithubAccount savedEntity = captor.getValue();
        assertNotNull(savedEntity.getAccessTokenEncrypted());
        assertTrue(savedEntity.getAccessTokenEncrypted().startsWith("v1:"));
        assertNotEquals(rawAccessToken, savedEntity.getAccessTokenEncrypted());

        assertNotNull(savedEntity.getRefreshTokenEncrypted());
        assertTrue(savedEntity.getRefreshTokenEncrypted().startsWith("v1:"));
        assertNotEquals(rawRefreshToken, savedEntity.getRefreshTokenEncrypted());

        // 3. Verify trusted internal getters decrypt the original token lossless
        when(githubAccountRepository.findByUserId(100L)).thenReturn(Optional.of(savedEntity));
        assertEquals(rawAccessToken, githubAccountService.getDecryptedAccessToken(100L));
        assertEquals(rawRefreshToken, githubAccountService.getDecryptedRefreshToken(100L));
    }

    @Test
    @DisplayName("RepositoryService: Should encrypt webhook secret before persistence and never expose it in returned objects")
    void testWebhookSecretEncryptedAndSanitized() {
        String rawSecret = "whsec_super_secret_hmac_signing_key";

        when(repositoryRepository.findByIdAndUserId(200L, 100L)).thenReturn(Optional.of(testRepository));

        ArgumentCaptor<Repository> captor = ArgumentCaptor.forClass(Repository.class);
        when(repositoryRepository.save(captor.capture())).thenAnswer(invocation -> invocation.getArgument(0));

        // Execute setWebhookSecret
        Repository response = repositoryService.setWebhookSecret(100L, 200L, rawSecret);

        // 1. Verify response object has sanitized secret
        assertNotNull(response);
        assertNull(response.getWebhookSecretEncrypted(), "Returned repository must never contain webhook secret");

        // 2. Verify persisted entity has encrypted secret
        Repository savedEntity = captor.getValue();
        assertNotNull(savedEntity.getWebhookSecretEncrypted());
        assertTrue(savedEntity.getWebhookSecretEncrypted().startsWith("v1:"));
        assertNotEquals(rawSecret, savedEntity.getWebhookSecretEncrypted());

        // 3. Verify trusted internal getters decrypt the original secret
        when(repositoryRepository.findByIdAndUserId(200L, 100L)).thenReturn(Optional.of(savedEntity));
        when(repositoryRepository.findById(200L)).thenReturn(Optional.of(savedEntity));

        assertEquals(rawSecret, repositoryService.getDecryptedWebhookSecret(100L, 200L));
        assertEquals(rawSecret, repositoryService.getDecryptedWebhookSecretByRepoId(200L));
    }

    @Test
    @DisplayName("RepositoryConfigurationService: Should encrypt environment variables before persistence and never expose them")
    void testEnvironmentVariablesEncryptedAndSanitized() {
        String rawEnvVars = "{\"DB_PASSWORD\":\"prod_secret_pass\",\"API_KEY\":\"secret_123\"}";

        when(configurationRepository.findByRepositoryIdAndRepositoryUserId(200L, 100L)).thenReturn(Optional.of(testConfig));

        ArgumentCaptor<RepositoryConfiguration> captor = ArgumentCaptor.forClass(RepositoryConfiguration.class);
        when(configurationRepository.save(captor.capture())).thenAnswer(invocation -> invocation.getArgument(0));

        // Execute updateEnvironmentVariables
        RepositoryConfiguration response = configurationService.updateEnvironmentVariables(100L, 200L, rawEnvVars);

        // 1. Verify response object has sanitized env vars
        assertNotNull(response);
        assertNull(response.getEnvVariablesEncrypted(), "Returned configuration must never contain environment variables");

        // 2. Verify persisted entity has encrypted env vars
        RepositoryConfiguration savedEntity = captor.getValue();
        assertNotNull(savedEntity.getEnvVariablesEncrypted());
        assertTrue(savedEntity.getEnvVariablesEncrypted().startsWith("v1:"));
        assertNotEquals(rawEnvVars, savedEntity.getEnvVariablesEncrypted());

        // 3. Verify trusted internal getter decrypts original env variables
        when(configurationRepository.findByRepositoryIdAndRepositoryUserId(200L, 100L)).thenReturn(Optional.of(savedEntity));
        assertEquals(rawEnvVars, configurationService.getDecryptedEnvironmentVariables(100L, 200L));
    }
}

