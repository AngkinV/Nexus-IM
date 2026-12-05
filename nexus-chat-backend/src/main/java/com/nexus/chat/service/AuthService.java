package com.nexus.chat.service;

import com.nexus.chat.dto.AuthResponse;
import com.nexus.chat.dto.LoginRequest;
import com.nexus.chat.dto.RegisterRequest;
import com.nexus.chat.dto.RegistrationPolicyResponse;
import com.nexus.chat.exception.BusinessException;
import com.nexus.chat.model.EmailVerificationCode.CodeType;
import com.nexus.chat.model.User;
import com.nexus.chat.repository.UserRepository;
import com.nexus.chat.security.JwtTokenProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor_ = @org.springframework.beans.factory.annotation.Autowired)
public class AuthService {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenProvider jwtTokenProvider;
    private final VerificationCodeService verificationCodeService;
    private final SecurityService securityService;
    private final FileAccessService fileAccessService;
    private final RegistrationPolicy registrationPolicy;
    private final LoginThrottle loginThrottle;
    private final PublicAuthPolicy authPolicy;

    /** Preserve the local policy for existing direct callers; Spring injects the configured policy. */
    public AuthService(UserRepository users, PasswordEncoder passwords, JwtTokenProvider jwt,
                       VerificationCodeService codes, SecurityService security, FileAccessService files,
                       RegistrationPolicy registration, LoginThrottle throttle) {
        this(users, passwords, jwt, codes, security, files, registration, throttle, new PublicAuthPolicy(false, false));
    }

    @org.springframework.beans.factory.annotation.Autowired
    private RecoveryAttemptLedger recoveryAttempts;

    public java.util.Map<String, Object> recoveryPolicy() {
        return java.util.Map.of("enabled", registrationPolicy.isEmailCodeRequired() && !authPolicy.singleSession(),
                "secondFactor", "required-if-enabled", "revokesAllSessions", true);
    }

    private void requireRecoveryAllowed() {
        if (!registrationPolicy.isEmailCodeRequired() || authPolicy.singleSession())
            throw new BusinessException("Password recovery is unavailable for this deployment");
    }

    @Transactional
    public void sendRecoveryCode(String email) {
        requireRecoveryAllowed();
        validateRecoveryEmail(email);
        recoveryAttempts.charge(email, "send", 3);
        if (userRepository.existsByEmail(email)) verificationCodeService.sendVerificationCode(email, CodeType.RESET_PASSWORD);
    }

    @Transactional
    public void resetPassword(String email, String code, String newPassword, String secondFactor) {
        requireRecoveryAllowed();
        validateRecoveryEmail(email);
        recoveryAttempts.charge(email, "reset", 5);
        if (newPassword == null || newPassword.length() < 8 || newPassword.length() > 128)
            throw new BusinessException("error.auth.password.too.short");
        Long id = userRepository.findIdForLogin(email).orElse(null);
        User user = id == null ? null : userRepository.findForSecurityUpdate(id).orElse(null);
        if (user == null || !email.equals(user.getEmail()) || !verificationCodeService.consumeRecoveryCode(email, code))
            throw new BusinessException("Invalid or expired recovery proof");
        securityService.requireRecoverySecondFactor(id, secondFactor);
        if (passwordEncoder.matches(newPassword, user.getPasswordHash())) throw new BusinessException("error.auth.password.same");
        user.setPasswordHash(passwordEncoder.encode(newPassword));
        userRepository.save(user);
        securityService.recordPasswordChange(id, newPassword);
        securityService.revokeAllSessionsForRecovery(id);
    }

    private void validateRecoveryEmail(String email) {
        if (email == null || email.length() > 100 || !email.matches("[^\\s@]+@[^\\s@]+\\.[^\\s@]+"))
            throw new BusinessException("Invalid recovery email");
    }

    public RegistrationPolicyResponse registrationPolicy() {
        return new RegistrationPolicyResponse(registrationPolicy.isInviteRequired(), registrationPolicy.isEmailCodeRequired());
    }

    /** Throws unless an email code may be sent or checked for this request. */
    public void requireEmailCodeAllowed(String inviteCode) {
        registrationPolicy.requireEmailCodeAllowed(inviteCode);
    }

    @Transactional
    public AuthResponse register(RegisterRequest request, String ip, String userAgent) {
        // First, so a request without a usable invite learns nothing about existing accounts.
        // Any failure below rolls this transaction back, which gives the use back.
        registrationPolicy.consumeInvite(request.getInviteCode());

        if (registrationPolicy.isEmailCodeRequired()) {
            // Verify the verification code first
            if (request.getVerificationCode() == null || request.getVerificationCode().isEmpty()) {
                throw new BusinessException("请输入邮箱验证码");
            }

            boolean codeValid = verificationCodeService.verifyCode(
                    request.getEmail(),
                    request.getVerificationCode(),
                    CodeType.REGISTER
            );

            if (!codeValid) {
                throw new BusinessException("验证码无效或已过期");
            }
        }

        // Check if username already exists
        if (userRepository.existsByUsername(request.getUsername())) {
            throw new BusinessException("error.auth.username.exists");
        }

        // Check if email already exists
        if (userRepository.existsByEmail(request.getEmail())) {
            throw new BusinessException("error.auth.email.exists");
        }

        // Create new user
        User user = new User();
        user.setEmail(request.getEmail());
        user.setUsername(request.getUsername());
        user.setPasswordHash(passwordEncoder.encode(request.getPassword()));
        user.setNickname(request.getNickname());
        user.setPhone(request.getPhone());
        user.setAvatarUrl(fileAccessService.authorizeAvatar(request.getAvatarUrl(), null));
        user.setIsOnline(true);

        User savedUser = userRepository.save(user);

        // Seed security settings (password set time + strength) and the first session.
        securityService.recordPasswordChange(savedUser.getId(), request.getPassword());
        String sessionToken = securityService.recordSuccessfulLogin(savedUser.getId(), ip, userAgent);

        // Generate JWT token carrying the session id.
        String token = jwtTokenProvider.generateToken(savedUser.getId(), savedUser.getUsername(), sessionToken);

        return new AuthResponse(
                token,
                savedUser.getId(),
                savedUser.getUsername(),
                savedUser.getNickname(),
                savedUser.getAvatarUrl(),
                savedUser.getEmail(),
                savedUser.getPhone(),
                savedUser.getBio(),
                savedUser.getProfileBackground());
    }

    @Transactional
    public AuthResponse login(LoginRequest request, String ip, String userAgent) {
        String usernameOrEmail = request.getUsernameOrEmail();

        // The public scalar lookup does not cache a stale user before waiting for the row lock.
        Long loginId = userRepository.findIdForLogin(usernameOrEmail).orElse(null);
        User user = loginId == null ? null : userRepository.findForSecurityUpdate(loginId).orElse(null);

        // One counter per account however it is named; names without an account are counted
        // as typed, so both cases answer alike.
        String throttleKey = user != null ? "user:" + user.getId()
                : "name:" + String.valueOf(usernameOrEmail).trim().toLowerCase(java.util.Locale.ROOT);
        loginThrottle.requireAllowed(throttleKey);

        if (user == null) {
            loginThrottle.failed(throttleKey);
            throw new BusinessException("error.auth.invalid.credentials");
        }

        if (!passwordEncoder.matches(request.getPassword(), user.getPasswordHash())) {
            // Record the failed attempt against the known user before rejecting.
            securityService.recordFailedLogin(user.getId(), ip, userAgent, "invalid_password");
            loginThrottle.failed(throttleKey);
            throw new BusinessException("error.auth.invalid.credentials");
        }
        // A password alone must neither issue a JWT nor replace the existing session when 2FA is enabled.
        try {
            securityService.requireLoginSecondFactor(user.getId(), request.getTwoFactorCode());
        } catch (BusinessException invalidFactor) {
            if (!"error.auth.2fa.required".equals(invalidFactor.getMessage())
                    && !"error.auth.2fa.not.setup".equals(invalidFactor.getMessage())) {
                securityService.recordFailedLogin(user.getId(), ip, userAgent, "invalid_second_factor");
                loginThrottle.failed(throttleKey);
            }
            throw invalidFactor;
        }

        // Update online status
        user.setIsOnline(true);
        userRepository.save(user);

        // Track the device session and a success entry in login history.
        String sessionToken = securityService.recordSuccessfulLogin(user.getId(), ip, userAgent);

        // Generate JWT token carrying the session id.
        String token = jwtTokenProvider.generateToken(user.getId(), user.getUsername(), sessionToken);
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override public void afterCommit() { loginThrottle.succeeded(throttleKey); }
                    });
        } else loginThrottle.succeeded(throttleKey);

        return new AuthResponse(
                token,
                user.getId(),
                user.getUsername(),
                user.getNickname(),
                user.getAvatarUrl(),
                user.getEmail(),
                user.getPhone(),
                user.getBio(),
                user.getProfileBackground());
    }

    @Transactional
    public void logout(Long userId, String sessionToken) {
        User user = authPolicy.singleSession()
                ? userRepository.findForSecurityUpdate(userId).orElseThrow(() -> new BusinessException("error.user.not.found"))
                : userRepository.findById(userId).orElseThrow(() -> new BusinessException("error.user.not.found"));
        securityService.requireCurrentSession(userId, sessionToken);
        user.setIsOnline(false);
        userRepository.save(user);

        // Remove the device session so it stops showing as active.
        securityService.endSession(userId, sessionToken);
    }

    @Transactional
    public void changePassword(Long userId, String currentPassword, String newPassword) {
        changePassword(userId, currentPassword, newPassword, null);
    }

    @Transactional
    public void changePassword(Long userId, String currentPassword, String newPassword, String currentSessionToken) {
        User user = authPolicy.singleSession()
                ? userRepository.findForSecurityUpdate(userId).orElseThrow(() -> new BusinessException("error.user.not.found"))
                : userRepository.findById(userId).orElseThrow(() -> new BusinessException("error.user.not.found"));
        securityService.requireCurrentSession(userId, currentSessionToken);

        if (currentPassword == null || !passwordEncoder.matches(currentPassword, user.getPasswordHash())) {
            throw new BusinessException("error.auth.password.incorrect");
        }
        if (newPassword == null || newPassword.length() < 8) {
            throw new BusinessException("error.auth.password.too.short");
        }
        if (passwordEncoder.matches(newPassword, user.getPasswordHash())) {
            throw new BusinessException("error.auth.password.same");
        }

        user.setPasswordHash(passwordEncoder.encode(newPassword));
        userRepository.save(user);

        // Persist the change time + recomputed strength for the security page.
        securityService.recordPasswordChange(userId, newPassword);
        if (authPolicy.singleSession()) {
            securityService.revokeOtherSessions(userId, currentSessionToken, "password_changed");
        }
    }

}
