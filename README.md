# api-gateway

**Shopora independent microservice** — Central entry point, service routing, and cross-cutting gateway configuration.

## Stack
- Java 21 / Spring Boot 3.5.7 / Maven
- Port: `8080`

## Run locally
Prerequisite: Java 21 and Maven 3.9+.

```bash
mvn clean spring-boot:run
```

Build JAR:
```bash
mvn clean package
java -jar target/api-gateway-0.0.1-SNAPSHOT.jar
```

Health endpoint: `http://localhost:8080/actuator/health`

## Docker
```bash
mvn clean package
docker build -t shopora-api-gateway .
docker run --rm -p 8080:8080 shopora-api-gateway
```

## Notes
This is an independently runnable starter, not a production-complete implementation. Add business rules, authorization, observability, persistence where applicable, integration tests, and deployment secrets before production.
