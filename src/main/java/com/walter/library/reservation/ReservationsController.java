package com.walter.library.reservation;

import com.walter.library.catalog.CatalogService;
import com.walter.library.catalog.Provider;
import com.walter.library.common.Pages;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import io.swagger.v3.oas.annotations.Operation;
import org.springframework.web.bind.annotation.*;

import static com.walter.library.security.SecurityConfig.userId;

@RestController
@RequestMapping("/api/v1/reservations")
class ReservationsController {
    private final Reservations reservations;
    private final CatalogService catalog;

    ReservationsController(Reservations reservations, CatalogService catalog) {
        this.reservations = reservations;
        this.catalog = catalog;
    }

    @Operation(summary = "Reservar un libro del catálogo", tags = "Reservas")
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    Reservations.Reservation reserve(JwtAuthenticationToken user, @Valid @RequestBody Reference body) {
        return reservations.reserve(userId(user), catalog.detail(body.provider(), body.externalId()));
    }

    @Operation(summary = "Listar mis reservas", tags = "Reservas")
    @GetMapping
    Pages<Reservations.Reservation> list(JwtAuthenticationToken user, @RequestParam(defaultValue = "0") int page,
                                          @RequestParam(defaultValue = "20") int size) {
        return reservations.list(userId(user), page, size);
    }

    @Operation(summary = "Cancelar una reserva propia", tags = "Reservas")
    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void cancel(JwtAuthenticationToken user, @PathVariable long id) {
        reservations.cancel(userId(user), id);
    }

    record Reference(@NotNull Provider provider, @NotBlank @Size(max = 40) String externalId) {}
}
