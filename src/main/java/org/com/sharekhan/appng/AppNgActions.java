package org.com.sharekhan.appng;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface AppNgActions extends JpaRepository<AppNgAction, UUID> {
}
