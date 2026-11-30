package com.glr.deenwallet;

import com.glr.deenwallet.monime.MonimeProperties;
import com.glr.deenwallet.pawapay.PawaPayProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Entry point of the DeenWallet API. Scheduling is enabled for the app's background jobs. */
@SpringBootApplication
@EnableConfigurationProperties({MonimeProperties.class, PawaPayProperties.class})
@EnableScheduling
public class DeenWalletApplication {

    public static void main(String[] args) {
        SpringApplication.run(DeenWalletApplication.class, args);
    }

}
