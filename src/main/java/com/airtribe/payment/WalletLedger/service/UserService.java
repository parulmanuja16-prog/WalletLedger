package com.airtribe.payment.WalletLedger.service;

import com.airtribe.payment.WalletLedger.dto.CreateUserRequest;
import com.airtribe.payment.WalletLedger.dto.UserResponse;
import com.airtribe.payment.WalletLedger.entity.User;
import com.airtribe.payment.WalletLedger.repository.UserRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class UserService {
    private final UserRepository userRepository;

    public UserService(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    @Transactional
    public UserResponse createUser(CreateUserRequest request) {
        User user = userRepository.save(new User(request.name(), request.email(), request.phone()));
        return convertEntityToDTO(user);
    }

    private UserResponse convertEntityToDTO(User user) {
        return new UserResponse(user.getId(), user.getName(), user.getEmail(), user.getPhone(),
                user.getKycStatus(), user.getCreatedAt());
    }
}