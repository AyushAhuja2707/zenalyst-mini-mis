FROM eclipse-temurin:17-jdk
WORKDIR /app
COPY lib ./lib
COPY src ./src
COPY build run ./
RUN chmod +x build run && ./build
ENTRYPOINT ["./run"]
# docker build -t zenmis . && docker run --rm -v "$PWD/data:/in" -v "$PWD/out:/out" zenmis --input /in --output /out
