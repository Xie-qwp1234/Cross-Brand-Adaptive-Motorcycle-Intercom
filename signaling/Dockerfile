FROM node:22-alpine
WORKDIR /srv/relay
COPY --chmod=644 package.json package-lock.json ./
RUN npm ci --omit=dev
COPY --chmod=644 relay.mjs hosted-ice.mjs ./
USER node
ENV SIGNAL_BIND_HOST=0.0.0.0
EXPOSE 8765
CMD ["node", "relay.mjs"]
