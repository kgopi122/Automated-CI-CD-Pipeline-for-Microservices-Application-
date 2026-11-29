package com.platform.cicd.auth;

import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.security.CustomUserDetails;
import com.platform.cicd.security.CustomUserDetailsService;
import com.platform.cicd.security.JwtService;
import com.platform.cicd.user.User;
import com.platform.cicd.user.UserRepository;
import com.platform.cicd.user.UserRole;
import com.platform.cicd.user.UserStatus;
import lombok.RequiredArgsConstructor;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.authentication.LockedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class AuthService {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final AuthenticationManager authenticationManager;
    private final JwtService jwtService;
    private final CustomUserDetailsService userDetailsService;

    @Transactional
    public AuthResponse register(RegisterRequest request) {
        String encodedPassword = passwordEncoder.encode(request.getPassword());

        if (userRepository.existsByEmail(request.getEmail())) {
            User existing = userRepository.findByEmail(request.getEmail()).orElse(null);
            if (existing != null && (existing.getPasswordHash() == null || existing.getPasswordHash().isBlank())) {
                existing.setPasswordHash(encodedPassword);
                if (request.getFullName() != null) {
                    existing.setFullName(request.getFullName());
                }
                existing.setStatus(UserStatus.ACTIVE);
                User savedUser = userRepository.save(existing);
                userDetailsService.registerCredential(savedUser.getId(), encodedPassword);
                CustomUserDetails userDetails = new CustomUserDetails(savedUser, encodedPassword);
                String token = jwtService.generateToken(userDetails);
                return AuthResponse.builder()
                        .token(token)
                        .tokenType("Bearer")
                        .user(UserProfileResponse.fromEntity(savedUser))
                        .build();
            }
            throw new ResourceConflictException("Email already in use: " + request.getEmail());
        }
        if (userRepository.existsByUsername(request.getUsername())) {
            User existing = userRepository.findByUsername(request.getUsername()).orElse(null);
            if (existing != null && (existing.getPasswordHash() == null || existing.getPasswordHash().isBlank())) {
                existing.setPasswordHash(encodedPassword);
                if (request.getFullName() != null) {
                    existing.setFullName(request.getFullName());
                }
                existing.setStatus(UserStatus.ACTIVE);
                User savedUser = userRepository.save(existing);
                userDetailsService.registerCredential(savedUser.getId(), encodedPassword);
                CustomUserDetails userDetails = new CustomUserDetails(savedUser, encodedPassword);
                String token = jwtService.generateToken(userDetails);
                return AuthResponse.builder()
                        .token(token)
                        .tokenType("Bearer")
                        .user(UserProfileResponse.fromEntity(savedUser))
                        .build();
            }
            throw new ResourceConflictException("Username already in use: " + request.getUsername());
        }

        User user = User.builder()
                .username(request.getUsername())
                .email(request.getEmail())
                .fullName(request.getFullName())
                .passwordHash(encodedPassword)
                .role(UserRole.ROLE_USER)
                .status(UserStatus.ACTIVE)
                .build();

        User savedUser = userRepository.save(user);

        userDetailsService.registerCredential(savedUser.getId(), encodedPassword);

        CustomUserDetails userDetails = new CustomUserDetails(savedUser, encodedPassword);
        String token = jwtService.generateToken(userDetails);

        return AuthResponse.builder()
                .token(token)
                .tokenType("Bearer")
                .user(UserProfileResponse.fromEntity(savedUser))
                .build();
    }

    @Transactional(readOnly = true)
    public AuthResponse login(LoginRequest request) {
        Authentication authentication = authenticationManager.authenticate(
                new UsernamePasswordAuthenticationToken(request.getUsernameOrEmail(), request.getPassword())
        );

        CustomUserDetails userDetails = (CustomUserDetails) authentication.getPrincipal();

        if (userDetails.getStatus() == UserStatus.SUSPENDED) {
            throw new LockedException("Account is suspended");
        }
        if (userDetails.getStatus() == UserStatus.DELETED || userDetails.getStatus() != UserStatus.ACTIVE) {
            throw new DisabledException("Account is inactive or deleted");
        }

        User user = userRepository.findById(userDetails.getId())
                .orElseThrow(() -> new ResourceNotFoundException("User not found with id: " + userDetails.getId()));

        String token = jwtService.generateToken(userDetails);

        return AuthResponse.builder()
                .token(token)
                .tokenType("Bearer")
                .user(UserProfileResponse.fromEntity(user))
                .build();
    }

    @Transactional(readOnly = true)
    public UserProfileResponse getCurrentUserProfile(CustomUserDetails principal) {
        if (principal == null || principal.getId() == null) {
            throw new BadCredentialsException("Unauthenticated request");
        }

        User user = userRepository.findById(principal.getId())
                .orElseThrow(() -> new ResourceNotFoundException("User not found with id: " + principal.getId()));

        if (user.getStatus() == UserStatus.SUSPENDED) {
            throw new LockedException("Account is suspended");
        }
        if (user.getStatus() == UserStatus.DELETED || user.getStatus() != UserStatus.ACTIVE) {
            throw new DisabledException("Account is inactive or deleted");
        }

        return UserProfileResponse.fromEntity(user);
    }
}

