package com.shwetraj.risk.repository;

import com.shwetraj.risk.entity.IpBlocklist;
import org.springframework.data.jpa.repository.JpaRepository;

public interface IpBlocklistRepository extends JpaRepository<IpBlocklist, String> {
}
