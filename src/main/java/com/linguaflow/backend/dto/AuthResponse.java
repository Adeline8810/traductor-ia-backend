package com.linguaflow.backend.dto;

public record AuthResponse(String token, String email, String rol, String nombre, String provider) {}
