package com.walter.library.message;

import com.walter.library.common.Pages;
import com.walter.library.message.Conversations.Conversation;
import com.walter.library.message.Conversations.Message;
import com.walter.library.message.Conversations.Status;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.*;

import static com.walter.library.security.SecurityConfig.userId;

@RestController
@RequestMapping("/api/v1")
class ConversationController {
    private final Conversations conversations;

    ConversationController(Conversations conversations) {
        this.conversations = conversations;
    }

    record Bonus(@NotBlank @Size(max = 4000) String content, boolean email) {}

    @PostMapping("/admin/users/{id}/bonus")
    @ResponseStatus(HttpStatus.CREATED)
    Conversation bonus(JwtAuthenticationToken admin, @PathVariable long id, @Valid @RequestBody Bonus body) {
        return conversations.bonus(userId(admin), id, body.content(), body.email());
    }

    @PostMapping("/conversations")
    @ResponseStatus(HttpStatus.CREATED)
    Conversation open(JwtAuthenticationToken reader, @Valid @RequestBody NewConversation body) {
        return conversations.open(userId(reader), body.subject(), body.content());
    }

    @GetMapping("/conversations")
    Pages<Conversation> list(JwtAuthenticationToken reader, @RequestParam(defaultValue = "0") int page,
                             @RequestParam(defaultValue = "20") int size) {
        return conversations.list(userId(reader), page, size);
    }

    @GetMapping("/admin/conversations")
    Pages<Conversation> listAdmin(@RequestParam(defaultValue = "0") int page,
                                  @RequestParam(defaultValue = "20") int size) {
        return conversations.list(null, page, size);
    }

    @GetMapping({"/conversations/{id}", "/admin/conversations/{id}"})
    Conversation get(JwtAuthenticationToken user, @PathVariable long id) {
        return conversations.conversation(id, reader(user), false);
    }

    @GetMapping({"/conversations/{id}/messages", "/admin/conversations/{id}/messages"})
    Pages<Message> messages(JwtAuthenticationToken user, @PathVariable long id,
                            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        return conversations.messages(id, reader(user), page, size);
    }

    @PostMapping({"/conversations/{id}/messages", "/admin/conversations/{id}/messages"})
    @ResponseStatus(HttpStatus.CREATED)
    Message reply(JwtAuthenticationToken user, @PathVariable long id, @Valid @RequestBody Reply body) {
        return conversations.reply(userId(user), id, reader(user) == null, body.content());
    }

    @PatchMapping({"/conversations/{id}/read", "/admin/conversations/{id}/read"})
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void read(JwtAuthenticationToken user, @PathVariable long id, @Valid @RequestBody Read body) {
        conversations.acknowledge(id, userId(user), reader(user) == null, body.throughMessageId());
    }

    @PatchMapping("/admin/conversations/{id}")
    Conversation status(JwtAuthenticationToken admin, @PathVariable long id, @Valid @RequestBody State body) {
        return conversations.status(userId(admin), id, body.status());
    }

    private static Long reader(JwtAuthenticationToken user) {
        return user.getAuthorities().stream().anyMatch(role -> role.getAuthority().equals("ROLE_ADMIN"))
            ? null : userId(user);
    }

    record NewConversation(@NotBlank @Size(max = 120) String subject, @NotBlank @Size(max = 4000) String content) {}
    record Reply(@NotBlank @Size(max = 4000) String content) {}
    record Read(@NotNull @Positive Long throughMessageId) {}
    record State(@NotNull Status status) {}
}
