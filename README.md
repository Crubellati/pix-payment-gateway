# hello-world-spring-boot

API backend **Hello World** em **Spring Boot 3.3.5** com **Java 21**.

## Requisitos

- Java 21+
- Maven 3.9+ (ou use o Maven Wrapper `./mvnw`)

## Endpoints

| Método | Rota     | Resposta        |
|--------|----------|-----------------|
| GET    | `/`      | `Hello World!`  |
| GET    | `/hello` | `Hello World!`  |

## Como rodar

```bash
mvn spring-boot:run
```

A aplicação sobe em `http://localhost:8080`.

Teste:

```bash
curl http://localhost:8080/hello
# Hello World!
```

## Como testar

```bash
mvn test
```

## Estrutura

```text
src/main/java/com/crubellati/helloworld/
├── HelloWorldApplication.java
└── controller/
    └── HelloController.java
src/main/resources/application.properties
src/test/java/com/crubellati/helloworld/HelloControllerTest.java
```
