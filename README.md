# Multi-User CI/CD Automation Platform

An automated, self-service CI/CD automation platform designed for development teams. The platform enables developers to connect their GitHub repositories, configure automated build pipelines, trigger and monitor execution via Jenkins, publish container images to GitHub Container Registry (GHCR), and deploy running applications into isolated preview environments.

---

## 🎯 Project Objective

To provide an end-to-end continuous integration and deployment experience where multiple users can manage build lifecycles and preview applications seamlessly through a web dashboard with real-time log streaming and instant preview URLs.

---

## 🛠 Technology Stack

| Layer | Technologies |
| :--- | :--- |
| **Frontend** | React.js, Vite, JavaScript, TailwindCSS |
| **Backend** | Java 21, Spring Boot 3, Maven (Modular Monolith) |
| **Database & Migrations** | MySQL 8, Spring Data JPA, Flyway |
| **Authentication & Security** | Spring Security, JWT, GitHub OAuth 2.0 |
| **CI Engine** | Jenkins (REST API integration & dynamic pipeline generation) |
| **Containerization & Registry** | Docker, GitHub Container Registry (GHCR) |
| **Reverse Proxy & Routing** | Nginx (dynamic preview domain and service routing) |
| **Real-time Updates** | Server-Sent Events (SSE) |

---

## 🚀 Planned Features

1. **User Authentication & Multi-Tenancy**
   - GitHub OAuth 2.0 single sign-on.
   - JWT-based API authentication and per-user project isolation.

2. **Repository & Pipeline Management**
   - Seamless GitHub repository and branch discovery.
   - Dynamic pipeline configuration and webhook event handling for commit/PR pushes.

3. **Automated Jenkins CI Integration**
   - Dynamic parameterization and triggering of Jenkins build jobs.
   - Real-time build status tracking and console log streaming via SSE.

4. **Container Registry Integration**
   - Automated image tagging and publishing to GitHub Container Registry (GHCR).

5. **Isolated Preview Deployments**
   - Deployment of built Docker containers into sandboxed environments.
   - Dynamic Nginx routing to generate unique preview URLs for running builds.
   - Automated cleanup and lifecycle management for idle preview containers.

---

## 📁 Repository Structure

```text
Automated-CICD-Pipeline/
├── backend/            # Spring Boot 3 modular monolith
├── frontend/           # React.js + Vite client
├── infra/              # Local orchestration (Docker, Jenkins, Nginx)
├── docs/               # System documentation
│   ├── architecture/   # Architecture decision records and design diagrams
│   └── api/            # API specifications and contracts
├── .editorconfig       # Code formatting rules
├── .gitignore          # Multi-stack ignore rules
└── README.md           # Project documentation
```

---

## 📌 Development Status

- **Current Stage**: Step 2 Complete (Root project structure and configurations established).
- **Next Stage**: Scaffolding backend and frontend foundations (Maven configuration and Vite setup).

