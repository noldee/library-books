package com.walter.library.auth.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record RegisterRequest(

    @NotBlank(message = "El nombre es obligatorio")
    @Size(max = 100)
    String name,

    @NotBlank(message = "El correo es obligatorio")
    @Email(message = "Correo inválido")
    @jakarta.validation.constraints.Pattern(regexp = "(?i)^[^@ ]+@gmail[.]com$", message = "Usa una cuenta de Gmail")
    @Size(max = 150)
    String email,

    @NotBlank(message = "La contraseña es obligatoria")
    @Size(min = 8, max = 72, message = "Usa entre 8 y 72 caracteres")
    String password

) {}