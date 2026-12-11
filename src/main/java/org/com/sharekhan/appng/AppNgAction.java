package org.com.sharekhan.appng;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "app_ng_actions")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor
public class AppNgAction {
    @Id
    private UUID id;

    @Column(nullable = false, length = 256)
    private String signature;

    @Column(nullable = false, length = 160)
    private String result;

    @Column(nullable = false)
    private Instant createdAt;

    void complete(String message) {
        result = message;
    }
}
