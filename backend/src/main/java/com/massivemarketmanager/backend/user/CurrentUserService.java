package com.massivemarketmanager.backend.user;

import lombok.RequiredArgsConstructor;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class CurrentUserService {

    private final UserRepository userRepository;
    private final UserMapper userMapper;

    /** Only for endpoints that need a token: JwtTokenFilter sets this principal. */
    public CurrentUser getCurrentUser() {
        return (CurrentUser) SecurityContextHolder.getContext().getAuthentication().getPrincipal();
    }

    public Long getCurrentUserId() {
        return getCurrentUser().id();
    }

    public boolean isCurrentUser(Long userId) {
        return getCurrentUserId().equals(userId);
    }

    public UserResponseDto getCurrentUserDto() {
        User user = userRepository.findById(getCurrentUserId()).orElseThrow();
        return userMapper.toResponseDto(user);
    }
}