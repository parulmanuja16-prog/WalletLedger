package com.airtribe.payment.WalletLedger.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import com.airtribe.payment.WalletLedger.entity.User;

@Repository
public interface UserRepository extends JpaRepository<User, Long> {

}
