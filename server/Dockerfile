FROM python:3.13-slim

RUN apt-get update \
    && apt-get install -y --no-install-recommends openssl qrencode tzdata \
    && rm -rf /var/lib/apt/lists/*

ENV PYTHONPATH=/opt/phone-backup PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1 LANG=C.UTF-8
COPY phone_backup /opt/phone-backup/phone_backup
COPY --chmod=755 packaging/docker-entrypoint.sh /usr/local/bin/phone-backup
# Fail the build, rather than the container, if a source file is missing
RUN python3 -c "import phone_backup.__main__, phone_backup.service"

HEALTHCHECK --interval=60s --timeout=10s --start-period=20s CMD ["phone-backup", "health"]
ENTRYPOINT ["phone-backup"]
CMD ["serve"]
