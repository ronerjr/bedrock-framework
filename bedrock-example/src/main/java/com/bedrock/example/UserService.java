package com.bedrock.example;

import com.bedrock.exception.BedrockValidationException;
import com.bedrock.ioc.BedrockComponent;
import com.bedrock.ioc.BedrockInject;

import java.util.List;

/**
 * 🎓 BEDROCK TUTORIAL: The Service Layer (Business Logic)
 * 
 * Notice: UserService now injects 'IUserRepository' instead of maintaining an in-memory map!
 * 
 * ARCHITECTURAL FLOW:
 * Client ➡️ HTTP Request ➡️ UserController ➡️ IUserService (UserService) ➡️ IUserRepository (SqliteUserRepository) ➡️ BedrockJdbc ➡️ SQLite DB
 * 
 * Every layer is strictly isolated behind interfaces (SOLID 'D').
 */
@BedrockComponent
public class UserService implements IUserService {

    private final IUserRepository userRepository;

    @BedrockInject
    public UserService(IUserRepository userRepository) {
        this.userRepository = userRepository;
    }

    @Override
    public List<UserResponse> findAll() {
        return userRepository.findAll();
    }

    @Override
    public UserResponse findById(String id) {
        return userRepository.findById(id).orElse(null);
    }

    @Override
    public UserResponse create(CreateUserRequest request) {
        requireBody(request);
        requireText("name", request.name());
        requireText("level", request.level());
        return userRepository.save(request);
    }

    @Override
    public UserResponse update(String id, UpdateUserRequest request) {
        requireBody(request);
        requireText("name", request.name());
        requireText("level", request.level());
        return userRepository.update(id, request).orElse(null);
    }

    private static final int MAX_FIELD_LENGTH = 100;

    private static void requireBody(Object request) {
        if (request == null) {
            throw new BedrockValidationException("body", null,
                    "Request body is required.",
                    "Send a JSON object with 'name' and 'level'.");
        }
    }

    private static void requireText(String field, String value) {
        if (value == null || value.isBlank()) {
            throw new BedrockValidationException(field, value,
                    "Field '" + field + "' is required and cannot be blank.",
                    "Send a non-empty '" + field + "' value.");
        }
        if (value.length() > MAX_FIELD_LENGTH) {
            throw new BedrockValidationException(field, null,
                    "Field '" + field + "' is longer than " + MAX_FIELD_LENGTH + " characters.",
                    "Shorten '" + field + "' to at most " + MAX_FIELD_LENGTH + " characters.");
        }
    }

    @Override
    public boolean delete(String id) {
        return userRepository.deleteById(id);
    }
}
