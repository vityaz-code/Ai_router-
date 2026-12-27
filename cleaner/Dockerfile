FROM python:3.13-slim
ENV PYTHONUNBUFFERED=1 PYTHONDONTWRITEBYTECODE=1
WORKDIR /app
COPY ttl_cleaner.py .
# Те же путь и UID, что у router-daily: иначе cleaner не сможет удалять его файлы.
RUN mkdir -p /data/tmp && chown -R 10001:10001 /data
USER 10001:10001
# exec-форма: python получает SIGTERM напрямую
CMD ["python", "ttl_cleaner.py"]
