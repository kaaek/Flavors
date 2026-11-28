package com.flavors.service;

import com.flavors.dto.LoginUser;

public interface AuthService {

    LoginUser authenticate(String email, String password);

    void recordLogout(long userId);
}
