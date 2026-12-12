FROM python:3.12-slim
WORKDIR /app
COPY server/server.py .
CMD ["python", "-u", "server.py"]
