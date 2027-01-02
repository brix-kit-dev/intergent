# What the container runs in which files are read (ADR-0007 rule 8): Apache Tika's own image, a program that reads the letters
# in the picture of a page, its models for Japanese across and down, of which the first reads English too, and a program that
# opens pictures in JPEG 2000. Ubuntu keeps its packages as they were at any time, so these are always the same ones.

# released 2026-12-09
FROM apache/tika:4.3.0@sha256:12c38d08541b5cfc5b2da7c1da8f561444fefed96a34ced42d3241c98f073864
USER 0:0
RUN set -eu; export DEBIAN_FRONTEND=noninteractive; \
    apt-get -o Acquire::Retries=10 --snapshot 20261222T000000Z update; \
    apt-get -o Acquire::Retries=10 --snapshot 20261222T000000Z install --yes --no-install-recommends \
        tesseract-ocr tesseract-ocr-jpn tesseract-ocr-jpn-vert libopenjp2-tools; \
    rm -rf /var/lib/apt/lists/* /var/cache/apt/archives/*.deb
