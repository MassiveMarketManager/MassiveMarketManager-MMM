package com.massivemarketmanager.backend.auth;

import java.util.List;
import org.springframework.data.repository.Repository;

/** Add and read only, like the rights of the application role on the table. */
public interface SecurityEventRepository extends Repository<SecurityEvent, Long> {

  SecurityEvent save(SecurityEvent event);

  List<SecurityEvent> findByUserIdOrderById(Long userId);
}
