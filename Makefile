.PHONY: up down logs build test test-docker clean

# Whole stack: app + PostgreSQL + Redis + Redpanda (Kafka API) + Prometheus
up:
	docker compose up --build -d
	@echo "UI:         http://localhost:8080"
	@echo "Swagger:    http://localhost:8080/swagger-ui.html"
	@echo "Prometheus: http://localhost:9090"

down:
	docker compose down -v

logs:
	docker compose logs -f app

build:
	mvn -B -DskipTests package

# Integration tests spin up their own PostgreSQL / Redis / Kafka via Testcontainers (Docker required).
test:
	mvn -B verify

# Same, but with no local JDK/Maven: runs Maven inside a Java 21 container against the host Docker daemon.
test-docker:
	docker run --rm \
	  -v "$(CURDIR)":/workspace -w /workspace \
	  -v tpay-m2:/root/.m2 \
	  -v /var/run/docker.sock:/var/run/docker.sock \
	  --add-host=host.docker.internal:host-gateway \
	  -e TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal \
	  -e TESTCONTAINERS_RYUK_DISABLED=true \
	  maven:3.9-eclipse-temurin-21 mvn -B verify

clean:
	mvn -B clean
