FROM eclipse-temurin:21-jdk-alpine
WORKDIR /app

COPY FinanceServer.java .
COPY web ./web

RUN javac FinanceServer.java

CMD ["java", "FinanceServer"]
