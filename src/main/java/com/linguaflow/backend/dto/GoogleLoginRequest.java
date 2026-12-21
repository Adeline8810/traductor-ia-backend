package com.linguaflow.backend.dto;

import jakarta.validation.constraints.NotBlank;

public record GoogleLoginRequest(@NotBlank String idToken, boolean recordar) {}
