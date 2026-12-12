package com.airtribe.payment.WalletLedger;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class WalletLedgerApplication {

	public static void main(String[] args) {
		SpringApplication.run(WalletLedgerApplication.class, args);
	}

}
