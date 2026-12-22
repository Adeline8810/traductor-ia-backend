package com.linguaflow.backend.dto;

public record SessionResponse(String email, String rol, String nombre, String provider, String token) {}
