package com.massivemarketmanager.backend;

import com.massivemarketmanager.backend.auth.InvitationCommand;
import com.massivemarketmanager.backend.config.AppProps;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration;

// Excluded so that Spring Boot does not create a default user and write its password to the log
@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)
@EnableConfigurationProperties(AppProps.class)
public class BackendApplication {

	public static void main(String[] args) throws InterruptedException {
		if (isCommand(args)) {
			System.exit(InvitationCommand.run(args));
		}
		HangWatchdog.start();
		SpringApplication.run(BackendApplication.class, args);
	}

	/**
	 * A word as first argument is always a command, also a misspelled one: it must never start a second
	 * web application with its scheduled jobs. The image itself passes no arguments.
	 */
	public static boolean isCommand(String... args) {
		return args.length > 0 && !args[0].startsWith("--");
	}

}
