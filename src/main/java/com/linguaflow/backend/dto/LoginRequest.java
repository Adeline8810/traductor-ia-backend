package com.linguaflow.backend.dto;

public record LoginRequest(String email, String password, boolean recordar) {}
