package com.walter.library.loan;

import java.time.Instant;

import com.walter.library.catalog.CatalogService;
import com.walter.library.catalog.Provider;
import com.walter.library.common.Pages;
import com.walter.library.loan.LoanService.Dates;
import com.walter.library.loan.LoanService.Loan;
import com.walter.library.request.LoanRequests;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.*;

import static com.walter.library.security.SecurityConfig.userId;

@RestController
@RequestMapping("/api/v1/loans")
class LoanController {
    private final CatalogService catalog;
    private final LoanService loans;
    private final LoanRequests requests;

    LoanController(CatalogService catalog, LoanService loans, LoanRequests requests) {
        this.catalog = catalog;
        this.loans = loans;
        this.requests = requests;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    Loan open(JwtAuthenticationToken user, @Valid @RequestBody Reference body) {
        long reader = userId(user);
        return loans.open(reader, reader, catalog.detail(body.provider(), body.externalId()),
            body.dueDate() == null ? null : new Dates(null, body.dueDate()));
    }

    @GetMapping("/me")
    Pages<Loan> list(JwtAuthenticationToken user, @RequestParam(required = false) LoanStatus status,
                     @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        return loans.list(userId(user), status, page, size);
    }

    @GetMapping("/me/requests")
    Pages<LoanRequests.Request> requests(JwtAuthenticationToken user, @RequestParam(defaultValue = "0") int page,
                                         @RequestParam(defaultValue = "20") int size) {
        return requests.list(userId(user), page, size);
    }

    @GetMapping("/{id}")
    Loan get(JwtAuthenticationToken user, @PathVariable long id) {
        return loans.owned(userId(user), id);
    }

    @GetMapping(value = "/{id}/read", produces = "text/plain;charset=UTF-8")
    ResponseEntity<String> read(JwtAuthenticationToken user, @PathVariable long id) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .contentType(MediaType.parseMediaType("text/plain;charset=UTF-8")).body(loans.read(userId(user), id));
    }

    @PostMapping("/{id}/return")
    Loan returnLoan(JwtAuthenticationToken user, @PathVariable long id) {
        return loans.returnLoan(userId(user), id);
    }

    @PostMapping("/{id}/renew")
    @ResponseStatus(HttpStatus.CREATED)
    LoanRequests.Request renew(JwtAuthenticationToken user, @PathVariable long id, @Valid @RequestBody Reason body) {
        return requests.request(userId(user), id, body.reason(), null);
    }

    @PostMapping("/{id}/change")
    @ResponseStatus(HttpStatus.CREATED)
    LoanRequests.Request change(JwtAuthenticationToken user, @PathVariable long id, @Valid @RequestBody Change body) {
        long reader = userId(user);
        loans.owned(reader, id);
        return requests.request(reader, id, body.reason(), catalog.detail(body.provider(), body.externalId()));
    }

    record Reference(@NotNull Provider provider, @NotBlank @Size(max = 40) String externalId, Instant dueDate) {}
    record Reason(@NotBlank @Size(max = 1000) String reason) {}
    record Change(@NotNull Provider provider, @NotBlank @Size(max = 40) String externalId,
                  @NotBlank @Size(max = 1000) String reason) {}
}

@RestController
@RequestMapping("/api/v1/admin")
class AdminLoanController {
    private final CatalogService catalog;
    private final LoanService loans;
    private final LoanRequests requests;

    AdminLoanController(CatalogService catalog, LoanService loans, LoanRequests requests) {
        this.catalog = catalog;
        this.loans = loans;
        this.requests = requests;
    }

    @GetMapping("/loans")
    Pages<Loan> list(@RequestParam(required = false) Long userId, @RequestParam(required = false) LoanStatus status,
                     @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        return loans.list(userId, status, page, size);
    }

    @PostMapping("/loans")
    @ResponseStatus(HttpStatus.CREATED)
    Loan create(JwtAuthenticationToken admin, @Valid @RequestBody NewLoan body) {
        return loans.open(userId(admin), body.userId(), catalog.detail(body.provider(), body.externalId()),
            new Dates(body.startDate(), body.dueDate()));
    }

    @PatchMapping("/loans/{id}")
    Loan update(JwtAuthenticationToken admin, @PathVariable long id, @Valid @RequestBody Period body) {
        return loans.update(userId(admin), id, new Dates(body.startDate(), body.dueDate()));
    }

    @PatchMapping("/loans/{id}/approve")
    Loan approve(JwtAuthenticationToken admin, @PathVariable long id, @Valid @RequestBody Period body) {
        loans.validateAvailability(id);
        return loans.approve(userId(admin), id, new Dates(body.startDate(), body.dueDate()));
    }

    @PatchMapping("/loans/{id}/reject")
    Loan reject(JwtAuthenticationToken admin, @PathVariable long id) {
        return loans.close(userId(admin), id, LoanStatus.REJECTED);
    }

    @PatchMapping("/loans/{id}/cancel")
    Loan cancel(JwtAuthenticationToken admin, @PathVariable long id) {
        return loans.close(userId(admin), id, LoanStatus.CANCELLED);
    }

    @GetMapping("/requests")
    Pages<LoanRequests.Request> requests(@RequestParam(defaultValue = "0") int page,
                                         @RequestParam(defaultValue = "20") int size) {
        return requests.list(null, page, size);
    }

    @PatchMapping("/requests/{id}/approve")
    LoanRequests.Request approveRequest(JwtAuthenticationToken admin, @PathVariable long id,
                                         @Valid @RequestBody Decision body) {
        requests.validateReplacement(id);
        return requests.resolve(userId(admin), id, true, body.adminResponse(), body.dueDate());
    }

    @PatchMapping("/requests/{id}/reject")
    LoanRequests.Request rejectRequest(JwtAuthenticationToken admin, @PathVariable long id,
                                        @Valid @RequestBody Decision body) {
        return requests.resolve(userId(admin), id, false, body.adminResponse(), null);
    }

    record NewLoan(@NotNull @Positive Long userId, @NotNull Provider provider,
                   @NotBlank @Size(max = 40) String externalId, Instant startDate, @NotNull Instant dueDate) {}
    record Period(Instant startDate, @NotNull Instant dueDate) {}
    record Decision(@NotBlank @Size(max = 1000) String adminResponse, Instant dueDate) {}
}
