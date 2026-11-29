# Automated CI/CD Pipeline for Microservices Application

<p align="center">
  <strong>A Multi-User CI/CD Automation Platform for Repository Integration, Build Orchestration, and Real-Time Monitoring</strong>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Java-21-orange?logo=openjdk" />
  <img src="https://img.shields.io/badge/Spring%20Boot-3.x-brightgreen?logo=springboot" />
  <img src="https://img.shields.io/badge/React-18-blue?logo=react" />
  <img src="https://img.shields.io/badge/Docker-BuildKit-blue?logo=docker" />
  <img src="https://img.shields.io/badge/Jenkins-CI/CD-D24939?logo=jenkins" />
  <img src="https://img.shields.io/badge/MySQL-8.0-4479A1?logo=mysql" />
</p>

---

## Project Overview

The **Automated CI/CD Pipeline for Microservices Application** is a web-based, multi-user Continuous Integration and Continuous Delivery (CI/CD) automation platform designed to simplify repository integration, build orchestration, and pipeline monitoring for software projects, particularly microservices-based applications.

Traditional CI/CD workflows often require developers to configure multiple tools, manage build environments, monitor execution logs, and troubleshoot failures independently. This platform brings these activities together through a centralized dashboard.

The application integrates GitHub for source-code management, Jenkins for build orchestration, and Docker BuildKit for container image build integration. It provides real-time build progress, execution-stage tracking, progressive logs, and build cancellation capabilities.

The platform also includes secure authentication, GitHub OAuth integration, webhook processing, and tenant-isolated repository and build management.

## Key Objectives

- Centralize CI/CD pipeline management through a web-based dashboard.
- Simplify GitHub repository integration and webhook-based event processing.
- Automate and coordinate build workflows using Jenkins and Docker BuildKit.
- Provide real-time visibility into build execution and pipeline progress.
- Maintain secure, user-specific repository and build information.
- Improve build troubleshooting through progressive logs and execution-stage tracking.
- Provide a foundation for extending the platform with deployment automation.

## Key Features

### 1. User Authentication and Security
- JWT-based authentication and authorization.
- Secure user access to platform functionality.
- GitHub OAuth integration.
- Tenant-isolated repository and build management.
- AES-256-GCM encryption for sensitive credentials.

### 2. GitHub Integration
- Connect GitHub accounts and repositories.
- Integrate webhook events for repository activity.
- Process incoming webhook payloads.
- Manage repository information through the dashboard.
- Support repository-specific CI/CD workflows.

### 3. CI/CD Build Orchestration
- Jenkins integration for build orchestration.
- Docker BuildKit integration for container image builds.
- Build execution-stage tracking.
- Build status monitoring.
- Build cancellation handling.
- Centralized build management.

### 4. Real-Time Monitoring
- Server-Sent Events (SSE) for live updates.
- Progressive build log streaming.
- Real-time execution status.
- Build-stage progress monitoring.
- Centralized visibility into pipeline activity.

### 5. Deployment Metadata Management
- Centralized deployment-related metadata management.
- Repository and build association.
- Foundation for future deployment workflow extensions.

**Note:** Deployment metadata management is included in the current platform. A complete automated deployment runtime is not currently implemented.

---

## System Architecture

The platform follows a frontend-backend architecture.

```text
                 +----------------------+
                 |      Developer       |
                 +----------+-----------+
                            |
                            v
                 +----------------------+
                 |    React Frontend    |
                 |   Vite Dashboard     |
                 +----------+-----------+
                            |
                     REST API / SSE
                            |
                            v
                 +----------------------+
                 |   Spring Boot API    |
                 |                      |
                 | Authentication       |
                 | GitHub Integration   |
                 | Repository Management|
                 | Build Orchestration  |
                 | Webhook Processing   |
                 +----------+-----------+
                            |
              +-------------+-------------+
              |             |             |
              v             v             v
        +-----------+ +-----------+ +-----------+
        |   MySQL   | |  Jenkins  | |  GitHub   |
        | Database  | | Build Jobs| |   OAuth   |
        +-----------+ +-----+-----+ +-----------+
                            |
                            v
                    +---------------+
                    | Docker BuildKit|
                    | Image Building |
                    +---------------+

                 Real-Time Monitoring
                            |
                            v
                    +---------------+
                    |  SSE Updates  |
                    |  Build Logs   |
                    +---------------+
                            |
                            v
                    +---------------+
                    | React Dashboard|
                    +---------------+
```

### Architecture Components

| Component | Responsibility |
|---|---|
| React Frontend | User interface and CI/CD dashboard |
| Spring Boot Backend | Business logic, APIs, authentication, and orchestration |
| MySQL | Persistent application data |
| GitHub | Source-code repository integration and webhooks |
| Jenkins | Build job orchestration |
| Docker BuildKit | Container image build integration |
| SSE | Real-time build progress and log streaming |

The backend is implemented as a modular Spring Boot application. It integrates with external CI/CD tools rather than splitting the platform itself into microservices.

---

## Technology Stack

### Frontend

| Technology | Purpose |
|---|---|
| React.js 18 | Component-based user interface |
| Vite | Frontend development and build tooling |
| JavaScript | Frontend application logic |
| HTML5 | Application structure |
| CSS3 | Interface styling |
| Axios | HTTP communication with backend |
| React Router | Client-side navigation |

### Backend

| Technology | Purpose |
|---|---|
| Java 21 | Primary backend programming language |
| Spring Boot 3.x | Backend application framework |
| Spring Security | Authentication and security |
| Spring Data JPA | Database interaction |
| JWT | Token-based authentication |
| REST APIs | Frontend-backend communication |
| Server-Sent Events | Real-time updates |

### DevOps and CI/CD

| Technology | Purpose |
|---|---|
| Jenkins | CI/CD build orchestration |
| Docker | Containerization |
| Docker BuildKit | Container image build engine |
| GitHub OAuth | GitHub account authorization |
| GitHub Webhooks | Repository event integration |
| Git | Version control |

### Database and Security

| Technology | Purpose |
|---|---|
| MySQL 8 | Relational database |
| Flyway | Database schema versioning |
| AES-256-GCM | Sensitive credential encryption |
| JWT | Secure session authentication |

---

## Project Structure

The repository is organized into frontend, backend, and infrastructure components.

```text
Automated-CICD-Pipeline/
│
├── backend/
│   ├── src/
│   │   ├── main/
│   │   │   ├── java/
│   │   │   │   └── ... Spring Boot application packages
│   │   │   └── resources/
│   │   │       ├── application.yml
│   │   │       └── db/
│   │   │           └── migration/
│   │   └── test/
│   └── pom.xml
│
├── frontend/
│   ├── src/
│   │   ├── components/
│   │   ├── pages/
│   │   ├── services/
│   │   └── ...
│   ├── package.json
│   └── vite.config.js
│
├── infra/
│   └── ... Infrastructure configuration
│
├── docs/
│   └── ... Project documentation
│
├── docker-compose.yml
├── .gitignore
└── README.md
```

*Note: The structure above is representative. Actual package and directory names may vary depending on the repository version.*

---

## Prerequisites

Install the following tools before running the application:

| Software | Requirement |
|---|---|
| Java JDK | 21 |
| Maven | 3.8+ |
| Node.js | 18+ |
| npm | Compatible with installed Node.js |
| MySQL | 8.0+ |
| Git | Latest stable version |
| Docker | Docker Engine or Docker Desktop |
| Jenkins | Running Jenkins instance |

You will also need:

- A GitHub account.
- A GitHub OAuth application or configured GitHub integration.
- Access to a Jenkins instance.
- Docker BuildKit support.

---

## Installation and Setup

### Step 1: Clone the Repository

```bash
git clone https://github.com/kgopi122/YOUR_REPOSITORY_NAME.git

cd YOUR_REPOSITORY_NAME
```

Replace `YOUR_REPOSITORY_NAME` with your actual GitHub repository name.

### Step 2: Configure the Database

Start MySQL and create the application database:

```sql
CREATE DATABASE cicd_platform;
```

Configure your database credentials in the backend environment.

### Step 3: Configure Environment Variables

Create a `.env` file in the backend directory or use the configuration method supported by your backend.

Example configuration:

```env
# Database Configuration
DB_HOST=localhost
DB_PORT=3306
DB_NAME=cicd_platform
DB_USERNAME=root
DB_PASSWORD=your_mysql_password

# GitHub OAuth Configuration
GITHUB_CLIENT_ID=your_github_client_id
GITHUB_CLIENT_SECRET=your_github_client_secret

# Security Configuration
JWT_SECRET=your_secure_jwt_secret
ENCRYPTION_KEY=your_32_byte_encryption_key

# Jenkins Configuration
JENKINS_URL=http://localhost:8080
JENKINS_USERNAME=your_jenkins_username
JENKINS_API_TOKEN=your_jenkins_api_token
```

**Important:**
- Use your own credentials.
- Generate strong secrets for JWT and encryption.
- Configure GitHub OAuth callback URLs according to your application settings.
- Never commit `.env` files or actual credentials to GitHub.
- The variable names above are illustrative; verify them against the backend configuration before running the application.

### Step 4: Start the Backend

Navigate to the backend directory:

```bash
cd backend
```

Build the application:

```bash
mvn clean install
```

Run the Spring Boot application:

```bash
mvn spring-boot:run
```

The backend will start on its configured application port.

### Step 5: Start the Frontend

Open another terminal:

```bash
cd frontend
```

Install dependencies:

```bash
npm install
```

Start the development server:

```bash
npm run dev
```

Open the frontend URL displayed in the terminal, typically:

```text
http://localhost:5173
```

### Step 6: Configure Jenkins and Docker

1. Start your Jenkins instance.
2. Configure the required Jenkins credentials and API access.
3. Configure the Jenkins URL and authentication details in the backend.
4. Ensure Docker is installed and running.
5. Verify Docker BuildKit availability.
6. Configure the backend's Jenkins and BuildKit integration settings.
7. Verify connectivity between the backend, Jenkins, and Docker environment.

The exact integration settings depend on your local environment and application configuration.

---

## How to Use the Application

### Step 1: Register and Log In
- Open the application in your browser.
- Create an account or log in.
- Authenticate using the configured authentication flow.

### Step 2: Connect GitHub
- Open the GitHub integration section.
- Authorize the application through GitHub OAuth.
- Connect the required repositories.

### Step 3: Configure a Repository
- Select a connected repository.
- Provide the required repository and pipeline configuration.
- Configure the relevant build integration settings.

### Step 4: Manage Build Workflows
- Initiate a configured build workflow when build execution is enabled.
- Monitor the build status through the dashboard.
- View execution stages and progressive logs.
- Track build progress through real-time updates.
- Cancel supported running builds when required.

### Step 5: Review Build Information
- Inspect build execution details.
- Review logs and build stages.
- Identify failures and troubleshoot the relevant execution stage.
- Review associated deployment metadata.

*Actual build execution requires correctly configured integrations and an enabled execution environment.*

---

## Application Highlights

The platform focuses on the following engineering capabilities:

- Multi-user application architecture.
- Secure authentication and authorization.
- GitHub OAuth and webhook integration.
- CI/CD orchestration using Jenkins.
- Docker BuildKit integration.
- Real-time monitoring using SSE.
- Progressive log streaming.
- Tenant-isolated data management.
- Secure credential handling.
- Centralized pipeline and build visibility.

---

## Future Enhancements

Potential improvements to extend the platform include:

- Complete automated deployment execution.
- Kubernetes-based deployment orchestration.
- Support for additional CI/CD providers.
- Advanced pipeline visualization.
- Build analytics and performance dashboards.
- Automated test execution and reporting.
- Role-based access control enhancements.
- Notifications for build success and failure.
- Pipeline templates for different application architectures.

---

## Security Considerations

Security is an important part of the platform.

- JWT-based authentication.
- GitHub OAuth integration.
- Encrypted sensitive credentials using AES-256-GCM.
- Tenant-isolated repository and build management.
- Environment-based configuration for sensitive values.
- Webhook processing and integration security.

**Deployment recommendation:** Before exposing the platform publicly, configure HTTPS, secure secrets management, webhook signature verification, restricted Jenkins access, and appropriate Docker execution isolation.

---

## Author

**Kambhampati Gopi Sai**

- GitHub: [@kgopi122](https://github.com/kgopi122)
- LinkedIn: [gsai122](https://linkedin.com/in/gsai122)
- LeetCode: [gsai122](https://leetcode.com/gsai122)

Computer Science and Engineering Student  
Interested in Software Engineering, Backend Development, DevOps, Cloud Computing, and CI/CD Automation.

---

## License

This project is currently available for educational and portfolio purposes.

A formal open-source license can be added by including a `LICENSE` file in the repository.

---

<p align="center">
  <strong>Built by Kambhampati Gopi Sai</strong><br/>
  <sub>Automating build workflows. Simplifying CI/CD management.</sub>
</p>
