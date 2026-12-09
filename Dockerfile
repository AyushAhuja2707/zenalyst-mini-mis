FROM python:3.12-slim
WORKDIR /app
COPY zenmis ./zenmis
COPY run run.py ./
RUN chmod +x run
ENTRYPOINT ["./run"]
# docker build -t zenmis . && docker run --rm -v "$PWD/data:/in" -v "$PWD/out:/out" zenmis --input /in --output /out
