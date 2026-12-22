package com.linguaflow.backend.service;

import com.linguaflow.backend.dto.AuthResponse;
import com.linguaflow.backend.dto.LoginRequest;
import com.linguaflow.backend.dto.RegisterRequest;
import com.linguaflow.backend.dto.GoogleLoginRequest;
import com.linguaflow.backend.dto.SessionResponse;
import com.linguaflow.backend.entity.Usuario;
import com.linguaflow.backend.repository.UsuarioRepository;
import com.linguaflow.backend.security.JwtService;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.client.JdkClientHttpRequestFactory;

import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.stereotype.Service;

@Service
public class AuthService {

    private static final RestClient GOOGLE_CLIENT = createGoogleClient();

    private final UsuarioRepository usuarioRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final String googleClientId;

    private static RestClient createGoogleClient() {
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(Duration.ofSeconds(8));
        return RestClient.builder().requestFactory(requestFactory).build();
    }

    public AuthService(
            UsuarioRepository usuarioRepository,
            PasswordEncoder passwordEncoder,
            JwtService jwtService,
            @Value("${app.google.client-id}") String googleClientId) {
        this.usuarioRepository = usuarioRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.googleClientId = googleClientId;
    }

    public AuthResponse login(LoginRequest request) {
        if (request.email() == null || request.password() == null) {
            throw new BadCredentialsException("Credenciales invalidas");
        }
        String emailNormalizado = request.email().trim().toLowerCase();
        Usuario usuario = usuarioRepository.findByEmail(emailNormalizado)
                .orElseThrow(() -> new BadCredentialsException("Credenciales invalidas"));

        if (usuario.getPasswordHash() == null
                || !passwordEncoder.matches(request.password(), usuario.getPasswordHash())) {
            throw new BadCredentialsException("Credenciales invalidas");
        }

        String token = jwtService.generateToken(usuario.getEmail(), usuario.getRol(), request.recordar());
        return new AuthResponse(token, usuario.getEmail(), usuario.getRol(), usuario.getNombre(), usuario.getProvider());
    }

    public AuthResponse register(RegisterRequest request) {
        if (request.email() == null || request.password() == null || request.password().length() < 8
                || request.nombre() == null || request.nombre().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Completa nombre, correo y contraseña de al menos 8 caracteres.");
        }
        String email = request.email().trim().toLowerCase();
        if (usuarioRepository.findByEmail(email).isPresent()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Ese correo ya está registrado.");
        }

        Usuario usuario = new Usuario();
        usuario.setEmail(email);
        usuario.setNombre(request.nombre().trim());
        usuario.setPasswordHash(passwordEncoder.encode(request.password()));
        usuario.setProvider("LOCAL");
        usuario.setRol("USER");
        usuarioRepository.save(usuario);
        return new AuthResponse(jwtService.generateToken(email, usuario.getRol(), request.recordar()), email, usuario.getRol(), usuario.getNombre(), usuario.getProvider());
    }

    public AuthResponse loginWithGoogle(GoogleLoginRequest request) {
        try {
            var claims = GOOGLE_CLIENT.get()
                    .uri(uri -> uri.scheme("https").host("oauth2.googleapis.com").path("tokeninfo")
                            .queryParam("id_token", request.idToken()).build())
                    .retrieve().body(GoogleTokenInfo.class);
            if (claims == null || !googleClientId.equals(claims.aud()) || !"true".equalsIgnoreCase(claims.email_verified())
                    || claims.email() == null || claims.sub() == null) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "La cuenta de Google no pudo verificarse.");
            }
            String email = claims.email().trim().toLowerCase();
            Usuario usuario = usuarioRepository.findByEmail(email).orElseGet(() -> {
                Usuario nuevo = new Usuario();
                nuevo.setEmail(email);
                nuevo.setNombre(claims.name() == null || claims.name().isBlank() ? email : claims.name());
                nuevo.setProvider("GOOGLE");
                nuevo.setProviderId(claims.sub());
                nuevo.setRol("USER");
                return usuarioRepository.save(nuevo);
            });
            if ("GOOGLE".equals(usuario.getProvider()) && usuario.getProviderId() == null) {
                usuario.setProviderId(claims.sub());
                usuarioRepository.save(usuario);
            }
            return new AuthResponse(jwtService.generateToken(email, usuario.getRol(), request.recordar()), email, usuario.getRol(), usuario.getNombre(), usuario.getProvider());
        } catch (ResponseStatusException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "No se pudo validar la sesión de Google.");
        }
    }

    public SessionResponse currentSession(String email) {
        String normalizedEmail = email == null ? "" : email.trim().toLowerCase();
        Usuario usuario = usuarioRepository.findByEmail(normalizedEmail)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "La cuenta ya no está disponible."));
        // Sliding session token: the frontend still enforces the six-minute idle timeout.
        String renewedToken = jwtService.generateToken(usuario.getEmail(), usuario.getRol(), true);
        return new SessionResponse(usuario.getEmail(), usuario.getRol(), usuario.getNombre(), usuario.getProvider(), renewedToken);
    }

    private record GoogleTokenInfo(String aud, String email, String email_verified, String sub, String name) {}
}
