package reader.server;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class ReaderServer {
    public static void main(String[] args) {
        SpringApplication.run(ReaderServer.class, args);
    }
}
