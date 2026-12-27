FROM python:3.13-slim
ENV PYTHONUNBUFFERED=1 PYTHONDONTWRITEBYTECODE=1
WORKDIR /app
COPY ttl_cleaner.py .
# Тот же UID, что у router: иначе cleaner не сможет удалять его файлы.
RUN mkdir /daily_tmp && chown 10001:10001 /daily_tmp
USER 10001:10001
# exec-форма: python получает SIGTERM напрямую
CMD ["python", "ttl_cleaner.py"]
